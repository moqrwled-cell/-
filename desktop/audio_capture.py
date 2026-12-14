import time
import math
from collections import deque
import numpy as np
import pyaudiowpatch as pyaudio
from scipy.signal import resample_poly
from PyQt6.QtCore import QThread, pyqtSignal

def resample_audio(audio_data: np.ndarray, orig_sr: int, target_sr: int = 16000) -> np.ndarray:
    if orig_sr == target_sr:
        return audio_data
    g = math.gcd(orig_sr, target_sr)
    up = target_sr // g
    down = orig_sr // g
    return resample_poly(audio_data, up, down).astype(np.float32)

class AudioCaptureThread(QThread):
    audio_segment_ready = pyqtSignal(np.ndarray)
    audio_level_updated = pyqtSignal(float)
    status_changed = pyqtSignal(str)

    def __init__(self, config):
        super().__init__()
        self.config = config
        self.running = False

    def stop(self):
        self.running = False
        self.wait(1000)

    def run(self):
        self.running = True
        p = pyaudio.PyAudio()
        stream = None

        try:
            try:
                wasapi_info = p.get_host_api_info_by_type(pyaudio.paWASAPI)
            except Exception as e:
                self.status_changed.emit(f"خطأ: تعذر العثور على WASAPI ({e})")
                return

            default_speakers = p.get_device_info_by_index(wasapi_info["defaultOutputDevice"])
            loopback_device = None

            if default_speakers.get("isLoopbackDevice"):
                loopback_device = default_speakers
            else:
                for dev in p.get_loopback_device_info_generator():
                    if default_speakers["name"] in dev["name"]:
                        loopback_device = dev
                        break

            if loopback_device is None:
                for dev in p.get_loopback_device_info_generator():
                    loopback_device = dev
                    break

            if loopback_device is None:
                self.status_changed.emit("خطأ: لم يتم العثور على جهاز صوت Loopback في النظام")
                return

            sample_rate = int(loopback_device["defaultSampleRate"])
            channels = int(loopback_device["maxInputChannels"])
            
            # حزم صوتية سريعة بحجم 40 مللي ثانية فقط
            chunk_ms = 0.04
            chunk_samples = int(sample_rate * chunk_ms)

            stream = p.open(
                format=pyaudio.paInt16,
                channels=channels,
                rate=sample_rate,
                input=True,
                input_device_index=loopback_device["index"],
                frames_per_buffer=chunk_samples
            )

            is_speaking = False
            pre_buffer = deque(maxlen=5)  # 200ms قبل بداية الكلمة لعدم قص أول حرف
            speech_chunks = []
            silence_duration = 0.0
            total_speech_time = 0.0

            base_vad = float(self.config.get("vad_threshold", 0.005))
            min_speech_duration = float(self.config.get("min_speech_duration", 0.22))
            silence_timeout = float(self.config.get("silence_duration", 0.16))
            max_speech_duration = float(self.config.get("max_speech_duration", 1.0))

            noise_floor = base_vad * 0.4
            min_rms_win = 1.0
            win_frames = 0

            while self.running:
                try:
                    raw_bytes = stream.read(chunk_samples, exception_on_overflow=False)
                except Exception:
                    continue

                if not raw_bytes or not self.running:
                    break

                chunk_int16 = np.frombuffer(raw_bytes, dtype=np.int16)
                if len(chunk_int16) == 0:
                    continue

                chunk_float = chunk_int16.astype(np.float32) / 32768.0

                if channels > 1:
                    chunk_float = chunk_float.reshape(-1, channels).mean(axis=1)

                rms = float(np.sqrt(np.mean(chunk_float ** 2)))
                self.audio_level_updated.emit(min(rms * 12.0, 1.0))

                chunk_16k = resample_audio(chunk_float, sample_rate, 16000)

                # تحديث خط الأساس للضوضاء تلقائياً لتجاوز الموسيقى الخلفية الثابتة
                if rms < min_rms_win:
                    min_rms_win = rms
                win_frames += 1
                if win_frames >= 38:  # ~1.5 ثانية
                    noise_floor = max(0.0005, min(0.03, 0.7 * noise_floor + 0.3 * min_rms_win))
                    min_rms_win = 1.0
                    win_frames = 0

                vad_threshold = max(base_vad, noise_floor * 2.5)

                # آلية VAD السريعة مع Pre-roll والانقسام الذكي بين الكلمات
                if not is_speaking:
                    pre_buffer.append(chunk_16k)
                    if rms >= vad_threshold:
                        is_speaking = True
                        speech_chunks = list(pre_buffer)
                        speech_chunks.append(chunk_16k)
                        total_speech_time = len(speech_chunks) * chunk_ms
                        silence_duration = 0.0
                    else:
                        noise_floor = max(0.0005, min(0.03, 0.92 * noise_floor + 0.08 * rms))
                else:
                    speech_chunks.append(chunk_16k)
                    total_speech_time += chunk_ms

                    if rms >= vad_threshold * 0.75:
                        silence_duration = 0.0
                    else:
                        silence_duration += chunk_ms

                    # تقسيم ذكي سريع: عند صمت 160ms، أو وقفة قصيرة بعد 0.75s، أو الحد الأقصى 1.0s
                    end_silence = silence_duration >= silence_timeout
                    soft_dip = (total_speech_time >= 0.75 and rms < vad_threshold * 1.1)
                    hard_cap = total_speech_time >= max_speech_duration

                    if end_silence or soft_dip or hard_cap:
                        speech_len = total_speech_time - silence_duration
                        if (speech_len >= min_speech_duration or hard_cap) and len(speech_chunks) > 0:
                            full_segment = np.concatenate(speech_chunks)
                            self.audio_segment_ready.emit(full_segment)

                        if end_silence:
                            is_speaking = False
                            speech_chunks = []
                            pre_buffer.clear()
                            total_speech_time = 0.0
                            silence_duration = 0.0
                        else:
                            # إبقاء تداخل 160ms عند استمرار الكلام لعدم بتر الكلمات
                            speech_chunks = speech_chunks[-4:] if len(speech_chunks) > 4 else []
                            total_speech_time = len(speech_chunks) * chunk_ms
                            silence_duration = 0.0

        except Exception as e:
            self.status_changed.emit(f"خطأ في مسار الصوت: {e}")
        finally:
            if stream is not None:
                try:
                    stream.stop_stream()
                    stream.close()
                except Exception:
                    pass
            p.terminate()
