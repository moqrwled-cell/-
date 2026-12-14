import os
import io
import json
import time
import queue
import re
from concurrent.futures import ThreadPoolExecutor
import requests
import numpy as np
from scipy.io import wavfile
from faster_whisper import WhisperModel
from PyQt6.QtCore import QThread, pyqtSignal

try:
    import speech_recognition as sr_lib
    from speech_recognition.recognizers import google as sr_google
    HAS_GOOGLE_SPEECH = True
except Exception:
    HAS_GOOGLE_SPEECH = False

os.environ["HF_HUB_DISABLE_SYMLINKS_WARNING"] = "1"

# ذاكرة تخزين مؤقت للترجمات
TRANSLATION_CACHE = {}

# جلسة اتصال دائمة لسرعة الاستجابة للترجمة
HTTP_SESSION = requests.Session()
http_adapter = requests.adapters.HTTPAdapter(pool_connections=5, pool_maxsize=10, max_retries=1)
HTTP_SESSION.mount("https://", http_adapter)
HTTP_HEADERS = {
    "User-Agent": "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"
}

# جلسة اتصال دائمة لـ Groq لتفادي مصافحة TLS وتوفير 1000ms+ لكل طلب
GROQ_SESSION = requests.Session()
groq_adapter = requests.adapters.HTTPAdapter(pool_connections=5, pool_maxsize=10, max_retries=1)
GROQ_SESSION.mount("https://", groq_adapter)

# جلسة اتصال دائمة لمحرك Google Web Speech السريع (مجاني وبلا حد يومي ~550ms)
GOOGLE_SPEECH_SESSION = requests.Session()
gs_adapter = requests.adapters.HTTPAdapter(pool_connections=5, pool_maxsize=10, max_retries=1)
GOOGLE_SPEECH_SESSION.mount("https://", gs_adapter)

HALLUCINATIONS = {
    "thank you", "thank you very much", "thanks for watching", "thank you for watching",
    "thanks", "bye", "bye-bye", "goodbye", "you", "yeah", "okay", "ok", "oh", "ah", "eh", "mm", "mmm",
    "gracias", "muchas gracias", "gracias por ver", "gracias por ver el video", "gracias por acompañarnos",
    "suscríbete", "suscribete", "por favor suscríbete", "dale like", "hasta la próxima", "nos vemos",
    "subtitles by", "subtítulos realizados por", "subtítulos por", "traducido por", "amara.org",
    "adios", "adiós", "hola", "mbc 뉴스", "please subscribe", "subscribe", "silence", "música", "musica",
    "oh juana", "oh juan", "juana", "juan", "de de", "de", "y", "o", "en", "el", "la", "un"
}

ISOLATED_NOISE_WORDS = {
    "de", "y", "o", "en", "el", "la", "los", "las", "un", "una", "a", "que", "se",
    "oh", "ah", "eh", "mm", "hmm", "juana", "juan", "you", "bye"
}

def is_hallucination_or_loop(text: str, avg_logprob: float = -0.2, duration: float = 1.0, end_ts: float = 1.0) -> bool:
    """كشف هلوسات Whisper في الإسبانية والإنجليزية والتكرارات غير الحقيقية (مثل: Oh Juana, De de, Thank you)"""
    if not text:
        return True
    clean = re.sub(r'[¡!¿?.,،؛:\-\"\'♪🎶\[\]\(\)]', '', text)
    clean = re.sub(r'\s+', ' ', clean).strip().lower()
    if not clean or (len(clean) <= 1 and clean not in {"i", "a"}):
        return True

    words = [w for w in clean.split(" ") if w]
    if not words:
        return True

    if len(words) >= 2 and len(set(words)) == 1 and len(words[0]) <= 4:
        return True
    for i in range(len(words) - 2):
        if words[i] == words[i + 1] == words[i + 2]:
            return True

    if len(words) == 1 and clean in ISOLATED_NOISE_WORDS:
        return True

    if clean in {"oh juana", "oh juan", "de de"}:
        return True
    if any(p in clean for p in ("amara.org", "subtítulos", "subtitulos", "subtitles by", "gracias por ver", "thanks for watching")):
        return True
    if clean in HALLUCINATIONS and ((duration > 0.0 and end_ts > duration * 2.0) or duration < 1.5 or avg_logprob < -0.25):
        return True

    if avg_logprob < -0.72:
        return True
    if len(words) <= 3 and avg_logprob < -0.55:
        return True

    return False

def contains_arabic(text: str) -> bool:
    """التحقق من أن النص يحتوي فعلياً على حروف عربية"""
    if not text:
        return False
    return any('\u0600' <= c <= '\u06FF' for c in text)

def translate_to_arabic(text: str, source_lang: str = "auto") -> str:
    """
    ترجمة نص (إنجليزي أو إسباني أو غيره) إلى عربي بدقة وسرعة فائقة (~120ms)
    مع التحقق الصارم من أن النتيجة عربية وليست لاتينية
    """
    cleaned = text.strip()
    if not cleaned:
        return ""

    sl = source_lang if source_lang in ("en", "es") else "auto"
    cache_key = f"{sl}|{cleaned}"
    if cache_key in TRANSLATION_CACHE:
        return TRANSLATION_CACHE[cache_key]

    # 1. نقطة Google Chrome Extension الرسمية وفائقة السرعة
    try:
        url = "https://clients5.google.com/translate_a/t"
        params = {
            "client": "dict-chrome-ex",
            "sl": sl,
            "tl": "ar",
            "q": cleaned
        }
        resp = HTTP_SESSION.get(url, params=params, headers=HTTP_HEADERS, timeout=3)
        if resp.status_code == 200:
            data = resp.json()
            if isinstance(data, list) and len(data) > 0:
                parts = []
                for item in data:
                    p = item.strip() if isinstance(item, str) else (item[0].strip() if isinstance(item, list) and item else "")
                    if p:
                        parts.append(p)
                trans = " ".join(parts).strip()
                if contains_arabic(trans):
                    if len(TRANSLATION_CACHE) > 500:
                        TRANSLATION_CACHE.clear()
                    TRANSLATION_CACHE[cache_key] = trans
                    return trans
    except Exception:
        pass

    # 2. نقطة Google GTX كخيار بديل مع التعرف التلقائي على اللغة (إسباني / إنجليزي)
    try:
        url2 = "https://translate.googleapis.com/translate_a/single"
        params2 = {
            "client": "gtx",
            "sl": sl,
            "tl": "ar",
            "dt": "t",
            "q": cleaned
        }
        resp2 = HTTP_SESSION.get(url2, params=params2, headers=HTTP_HEADERS, timeout=3)
        if resp2.status_code == 200:
            data2 = resp2.json()
            translated = "".join([part[0] for part in data2[0] if part and part[0]]).strip()
            if contains_arabic(translated):
                TRANSLATION_CACHE[cache_key] = translated
                return translated
    except Exception:
        pass

    # 3. محرك بديل عبر Deep Translator
    try:
        from deep_translator import GoogleTranslator
        trans3 = GoogleTranslator(source=sl, target='ar').translate(cleaned)
        if contains_arabic(trans3):
            TRANSLATION_CACHE[cache_key] = trans3
            return trans3
    except Exception:
        pass

    return ""

# للتوافقية
translate_english_to_arabic = translate_to_arabic

def transcribe_with_groq_detailed(
    audio_float32: np.ndarray,
    api_key: str,
    lang: str = "auto",
    model_id: str = "whisper-large-v3-turbo"
):
    """تفريغ صوتي عبر Groq السحابي بصيغة verbose_json مع إرجاع حالة التوفر (ok / rate_limited / error)"""
    try:
        rms = float(np.sqrt(np.mean(audio_float32 ** 2)))
        peak = float(np.max(np.abs(audio_float32)))
        if peak < 0.0025 or rms < 0.0003:
            return "", "auto", "silent"

        audio_int16 = (np.clip(audio_float32, -1.0, 1.0) * 32767).astype(np.int16)
        buffer = io.BytesIO()
        wavfile.write(buffer, 16000, audio_int16)
        buffer.seek(0)

        url = "https://api.groq.com/openai/v1/audio/transcriptions"
        headers = {"Authorization": f"Bearer {api_key}"}
        files = {"file": ("audio.wav", buffer.read(), "audio/wav")}
        data = {
            "model": model_id,
            "temperature": "0.0",
            "response_format": "verbose_json"
        }
        if lang and lang != "auto":
            data["language"] = lang

        r = GROQ_SESSION.post(url, headers=headers, files=files, data=data, timeout=6)
        if r.status_code == 429:
            return "", "auto", "rate_limited"
        if r.status_code in (401, 403):
            return "", "auto", "auth_error"
        if r.status_code != 200:
            return "", "auto", f"http_{r.status_code}"

        res = r.json()
        duration = float(res.get("duration", 0.0))
        detected_lang = str(res.get("language", "")).lower()
        if lang in ("en", "es"):
            out_lang = lang
        elif "spanish" in detected_lang or detected_lang == "es":
            out_lang = "es"
        elif "english" in detected_lang or detected_lang == "en":
            out_lang = "en"
        else:
            out_lang = "auto"

        segments = res.get("segments", [])
        if not segments:
            raw = str(res.get("text", "")).strip()
            if is_hallucination_or_loop(raw, -0.3, duration, duration):
                return "", out_lang, "ok"
            return raw, out_lang, "ok"

        parts = []
        for seg in segments:
            seg_text = str(seg.get("text", "")).strip()
            if not seg_text:
                continue
            no_speech = float(seg.get("no_speech_prob", 0.0))
            avg_lp = float(seg.get("avg_logprob", 0.0))
            comp_ratio = float(seg.get("compression_ratio", 1.0))
            end_ts = float(seg.get("end", 0.0))

            if no_speech > 0.55 or comp_ratio > 2.2:
                continue
            if lang == "auto" and detected_lang and detected_lang not in {"english", "spanish", "en", "es"} and avg_lp < -0.45:
                continue
            if is_hallucination_or_loop(seg_text, avg_lp, duration, end_ts):
                continue
            if duration > 0.0 and end_ts > duration * 2.2 and avg_lp < -0.25:
                continue
            parts.append(seg_text)

        final_text = " ".join(parts).strip()
        if is_hallucination_or_loop(final_text, -0.2, duration, duration):
            return "", out_lang, "ok"
        return final_text, out_lang, "ok"
    except Exception:
        return "", "auto", "network_error"

def _call_google_speech_single(pcm_bytes: bytes, lang_tag: str):
    """استعلام فردي فائق السرعة عبر Google Speech v2 Keep-Alive"""
    try:
        ad = sr_lib.AudioData(pcm_bytes, 16000, 2)
        req = sr_google.create_request_builder(
            endpoint=sr_google.ENDPOINT,
            key=None,
            language=lang_tag,
            filter_level=0
        ).build(ad)
        url = req.full_url.replace("http://", "https://")
        headers = dict(req.header_items())
        r = GOOGLE_SPEECH_SESSION.post(url, data=req.data, headers=headers, timeout=4)
        if r.status_code != 200:
            return "", 0.0, False

        best_txt, best_conf = "", 0.0
        for line in r.text.splitlines():
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
                results = obj.get("result", [])
                if results:
                    alts = results[0].get("alternative", [])
                    if alts:
                        txt = str(alts[0].get("transcript", "")).strip()
                        conf = float(alts[0].get("confidence", 0.72))
                        if txt:
                            best_txt = txt
                            best_conf = conf
            except Exception:
                pass
        return best_txt, best_conf, True
    except Exception:
        return "", 0.0, False

def transcribe_with_google_speech(audio_float32: np.ndarray, lang: str = "auto"):
    """تفريغ صوتي فائق السرعة ومجاني بلا حدود يومية (~550ms) عبر Google Speech v2"""
    if not HAS_GOOGLE_SPEECH:
        return "", "auto", False

    rms = float(np.sqrt(np.mean(audio_float32 ** 2)))
    peak = float(np.max(np.abs(audio_float32)))
    if peak < 0.0025 or rms < 0.0003:
        return "", "auto", True

    # تضخيم خفيف للصوت المنخفض لتسمعه الخدمة بوضوح
    if peak < 0.5:
        gain = min(0.6 / peak, 12.0)
        audio_scaled = np.clip(audio_float32 * gain, -1.0, 1.0)
    else:
        audio_scaled = np.clip(audio_float32, -1.0, 1.0)

    pcm_bytes = (audio_scaled * 32767).astype(np.int16).tobytes()

    if lang == "en":
        txt, _, ok = _call_google_speech_single(pcm_bytes, "en-US")
        return txt, "en", ok
    elif lang == "es":
        txt, _, ok = _call_google_speech_single(pcm_bytes, "es-ES")
        return txt, "es", ok
    else:
        # في الوضع التلقائي، نفحص الإنجليزية والإسبانية بالتوازي في نفس اللحظة (~550ms)
        with ThreadPoolExecutor(max_workers=2) as pool:
            f_en = pool.submit(_call_google_speech_single, pcm_bytes, "en-US")
            f_es = pool.submit(_call_google_speech_single, pcm_bytes, "es-ES")
            txt_en, conf_en, ok_en = f_en.result()
            txt_es, conf_es, ok_es = f_es.result()

        if not ok_en and not ok_es:
            return "", "auto", False
        if txt_es and (not txt_en or conf_es > conf_en):
            return txt_es, "es", True
        if txt_en:
            return txt_en, "en", True
        return "", "auto", True

def transcribe_with_groq(audio_float32: np.ndarray, api_key: str, lang: str = "auto") -> str:
    txt, _, status = transcribe_with_groq_detailed(audio_float32, api_key, lang, "whisper-large-v3-turbo")
    if status == "rate_limited":
        txt, _, _ = transcribe_with_groq_detailed(audio_float32, api_key, lang, "whisper-large-v3")
    return txt

class TranscriberThread(QThread):
    subtitle_ready = pyqtSignal(str, str)
    status_changed = pyqtSignal(str)

    def __init__(self, config):
        super().__init__()
        self.config = config
        self.running = False
        self.paused = False
        # طابور بحجم 1 فقط لمنع تراكم أي تأخير خلف الفيديو المباشر
        self.audio_queue = queue.Queue(maxsize=1)
        self.model = None
        self.loaded_model_name = None

    def set_paused(self, paused: bool):
        self.paused = paused
        if paused:
            try:
                while not self.audio_queue.empty():
                    self.audio_queue.get_nowait()
            except Exception:
                pass

    def _ensure_local_model(self, source_lang: str, configured_model: str, cpu_threads: int) -> bool:
        target_model = configured_model or "tiny.en"
        # إذا اختار المستخدم الإسبانية أو الوضع التلقائي وكان النموذج محصوراً بالإنجليزية، نبدّل للنموذج متعدد اللغات
        if source_lang in ("es", "auto") and target_model.endswith(".en"):
            target_model = target_model[:-3]  # "tiny.en" -> "tiny", "base.en" -> "base"

        if self.model is not None and self.loaded_model_name == target_model:
            return True

        self.status_changed.emit(f"جاري تشغيل المحرك المحلي المجاني ({target_model})...")
        try:
            self.model = WhisperModel(
                target_model,
                device="cpu",
                compute_type="int8",
                cpu_threads=cpu_threads
            )
            self.loaded_model_name = target_model
            self.status_changed.emit(f"المحرك المحلي جاهز ({target_model}) — يعمل بلا حدود ⚡")
            return True
        except Exception as e:
            self.status_changed.emit(f"خطأ في النموذج المحلي: {e}")
            return False

    def push_audio(self, audio_data: np.ndarray):
        try:
            if self.audio_queue.full():
                try:
                    self.audio_queue.get_nowait()
                except queue.Empty:
                    pass
            self.audio_queue.put_nowait(audio_data)
        except Exception:
            pass

    def stop(self):
        self.running = False
        try:
            while not self.audio_queue.empty():
                self.audio_queue.get_nowait()
        except Exception:
            pass
        try:
            self.audio_queue.put_nowait(None)
        except Exception:
            pass
        self.wait(1500)

    def run(self):
        self.running = True
        groq_key = self.config.get("groq_api_key", "").strip()
        model_name = self.config.get("model_name", "tiny.en")
        cpu_threads = int(self.config.get("cpu_threads", os.cpu_count() or 4))

        turbo_cooldown_until = 0.0
        v3_cooldown_until = 0.0
        google_speech_cooldown_until = 0.0

        # تدفئة قنوات الاتصال الدائمة دون استهلاك حصة التفريغ الصوتي
        self.status_changed.emit("جاري تدفئة قنوات الاتصال السريعة ⚡...")
        try:
            translate_to_arabic("warmup")
            if HAS_GOOGLE_SPEECH:
                GOOGLE_SPEECH_SESSION.head("https://www.google.com", timeout=2)
            if groq_key:
                GROQ_SESSION.get(
                    "https://api.groq.com/openai/v1/models",
                    headers={"Authorization": f"Bearer {groq_key}"},
                    timeout=3
                )
                self.status_changed.emit("جاهز بمحرك السرعة الفائقة (Groq + Google Speech ⚡)")
            elif HAS_GOOGLE_SPEECH:
                self.status_changed.emit("جاهز بمحرك Google السريع وبلا حد يومي ⚡")
            else:
                self._ensure_local_model(self.config.get("source_lang", "auto"), model_name, cpu_threads)
        except Exception:
            if HAS_GOOGLE_SPEECH:
                self.status_changed.emit("جاهز بالوضع السريع ⚡")
            else:
                self._ensure_local_model(self.config.get("source_lang", "auto"), model_name, cpu_threads)

        while self.running:
            try:
                audio_data = self.audio_queue.get(timeout=0.25)
            except queue.Empty:
                continue

            if audio_data is None or not self.running:
                break

            if self.paused or len(audio_data) < 2400:
                continue

            t0 = time.time()
            source_text = ""
            detected_sl = "auto"
            source_lang = self.config.get("source_lang", "auto")
            engine_tag = ""
            handled = False

            now = time.time()
            if groq_key:
                # المستوى 1: Groq whisper-large-v3-turbo (~250ms)
                if now >= turbo_cooldown_until:
                    source_text, detected_sl, status = transcribe_with_groq_detailed(
                        audio_data, groq_key, source_lang, "whisper-large-v3-turbo"
                    )
                    if status in ("ok", "silent"):
                        handled = True
                        engine_tag = "Groq Turbo"
                    elif status == "rate_limited":
                        turbo_cooldown_until = now + 900
                        self.status_changed.emit("⚠️ انتهى رصيد Turbo — تحويل تلقائي لـ Groq v3...")
                    elif status == "auth_error":
                        turbo_cooldown_until = now + 3600
                        v3_cooldown_until = now + 3600

                # المستوى 2: Groq whisper-large-v3 (~300ms Keep-Alive)
                if not handled and now >= v3_cooldown_until:
                    source_text, detected_sl, status = transcribe_with_groq_detailed(
                        audio_data, groq_key, source_lang, "whisper-large-v3"
                    )
                    if status in ("ok", "silent"):
                        handled = True
                        engine_tag = "Groq v3"
                    elif status == "rate_limited":
                        v3_cooldown_until = now + 900
                        self.status_changed.emit("⚡ انتهى رصيد Groq — التبديل لمحرك Google السريع (مجاني بلا حدود)")
                    elif status == "auth_error":
                        v3_cooldown_until = now + 3600

            # المستوى 3: محرك Google Speech v2 السريع (~550ms، مجاني بلا حد يومي وبدون ثقل المعالج!)
            if not handled and HAS_GOOGLE_SPEECH and now >= google_speech_cooldown_until:
                gs_txt, gs_lang, gs_ok = transcribe_with_google_speech(audio_data, source_lang)
                if gs_ok:
                    source_text = gs_txt
                    detected_sl = gs_lang
                    handled = True
                    engine_tag = "Google سريع"
                else:
                    google_speech_cooldown_until = now + 60

            # المستوى 4 (أوفلاين بالكامل): المحرك المحلي faster-whisper
            if not handled:
                if self._ensure_local_model(source_lang, model_name, cpu_threads):
                    try:
                        whisper_lang = None if source_lang == "auto" else source_lang
                        segments, info = self.model.transcribe(
                            audio_data,
                            language=whisper_lang,
                            beam_size=1,
                            best_of=1,
                            temperature=0.0,
                            condition_on_previous_text=False,
                            without_timestamps=True,
                            vad_filter=False
                        )
                        source_text = " ".join([s.text for s in segments]).strip()
                        engine_tag = "محلي"
                        if source_lang in ("en", "es"):
                            detected_sl = source_lang
                        elif getattr(info, "language", "") in ("en", "es"):
                            detected_sl = info.language
                    except Exception:
                        continue

            if source_text and len(source_text) >= 2:
                dur_s = len(audio_data) / 16000.0
                if is_hallucination_or_loop(source_text, -0.2, dur_s, dur_s):
                    continue

                ar_text = translate_to_arabic(source_text, detected_sl)
                elapsed = time.time() - t0

                if ar_text and contains_arabic(ar_text):
                    self.status_changed.emit(f"⚡ [{engine_tag}] تمت الترجمة في {elapsed:.2f} ثانية")
                    self.subtitle_ready.emit(source_text, ar_text)

        self.status_changed.emit("تم إيقاف المعالجة")
