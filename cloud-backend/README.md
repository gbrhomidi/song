# خدمة معالجة الصوت — FastAPI

Backend عملي لمعالجة ملفات صوتية، يعمل على CPU. يوفر رفع جلسات، ملفات مرجعية اختيارية مع سجل موافقة، تحليلاً أساسياً، مؤثرات DSP وتصدير WAV/MP3. تكامل فصل stems وتحويل الصوت اختياريان ويتطلبان إعداداً وأوزاناً مرخصة؛ لا تُعرض استجابة نجاح بدونهما، ولا يُدّعى ضمان مطابقة الهوية.

## التشغيل محلياً

```bash
python -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
uvicorn app:app --host 0.0.0.0 --port 7860
```

افتح `/docs` لتجربة الواجهة. الحد الافتراضي للرفع 100 MiB ويمكن تغييره عبر `MAX_UPLOAD_BYTES`. تحفظ البيانات تحت `AUDIO_DATA_DIR` (الافتراضي `/tmp/audio-backend`) في `sessions/` و`profiles/`. التخزين مؤقت؛ أضف سياسة احتفاظ/تنظيف دورية مناسبة. الملفات المرجعية بيانات شخصية حساسة: احمِ التخزين والنسخ الاحتياطية، واستخدم الحذف عند طلب المستخدم.

## المسارات

- `GET /health`: صحة API وتشخيص أولي لمحرك التحويل، توافر executable، وعدد نماذج RVC؛ لا يصبح `conversion_runtime_verified` صحيحًا إلا بعد نجاح تحويل فعلي في عملية الخادم الحالية.
- `GET /models`: معرفات نماذج RVC التي تشير إلى ملفات موجودة على الخادم (من دون كشف المسارات المحلية) وحالة اكتمال التهيئة الأساسية.
- `POST /upload` multipart `file`: إنشاء جلسة ورفع ملف المصدر؛ يعيد `session_id` واسم الملف.
- `POST /upload-vocals?session_id=...` multipart `file`: رفع vocals يدوي إلى الجلسة.
- `POST /upload-instrumental?session_id=...` multipart `file`: إضافة الإيقاع/الموسيقى إلى جلسة التسجيل كي يمكن دمجهما في `/render`.
- `POST /profiles` JSON: `{ "name": "...", "session_id": "...", "consent_confirmed": true, "model_id": "اختياري" }`. يجب تأكيد الموافقة صراحة، وأن تحتوي الجلسة `vocals.wav` أو `source.*`. يخزن المرجع تحت مجلد UUID آمن في `profiles/` مع بيانات وصفية وسجل نسخة الشروط `PROFILE_TERMS_VERSION` (الافتراضي `2026-12-01`). لا يستخرج backend أو يخزن بصمة هوية صوتية.
- `GET /profiles`: يعيد قائمة البيانات الوصفية فقط، لا بيانات الصوت.
- `DELETE /profiles/{id}`: يحذف مجلد الملف المرجعي بعد التحقق من UUID والمسار المحلول.
- `POST /convert` JSON: `{ "session_id": "...", "profile_id": "...", "consent_confirmed": true, "pitch_semitones": 0 }`. يتطلب تسجيل جلسة الإدخال وملفاً مرجعياً وموافقة. يستخدم `vocals.wav` كإدخال إن توفر، وإلا `source.*`. يعيد `session_id` واسم `converted.wav`. صيغة الاستعلام القديمة `POST /convert?session_id=...&pitch_semitones=0` ما زالت تعمل فقط إذا رُفع `vocals.wav`؛ لا تحتاج ملفاً مرجعياً. لا ضمان لمطابقة الهوية أو الأمانة الصوتية.
- `GET /files/{session_id}/{filename}`: تنزيل أسماء نواتج محددة فقط: `vocals.wav`, `converted.wav`, `instrumental_estimate.wav`, `render.wav`, `render.mp3`.
- `DELETE /sessions/{id}`: حذف جلسة وملفاتها بأمان.
- `POST /isolate` JSON `{ "session_id": "...", "fallback_instrumental": false }`: يستخدم Demucs عند ضبطه، وإلا 503. خيار fallback تقدير بدائي بإلغاء الوسط الستيريو، وليس فصلاً للمصادر.
- `GET /analyze?session_id=...`: معلومات مدة/قنوات ومستويات أساسية؛ تقديرات librosa اختيارية وقد تُستبدل بالنتيجة الأساسية إذا كان التسجيل قصيراً أو تعذر التحليل.
- `POST /render` JSON: `session_id`, `input_file` (`source` أو `vocals` أو `converted`), `pitch_semitones` (-12..12), `reverb` و`delay` (0..1), `chorus_voices` (0 أو 2..6), `low_db/mid_db/high_db` (-12..12), `normalize`, `instrumental_enabled`, `music_gain` (0..1), `format` (`wav`/`mp3`). يتطلب دمج instrumental وجود ملف في الجلسة.

## إعداد تحويل الصوت

الأوامر قوالب يضبطها مسؤول الخادم فقط. تنفذ كوسائط argv مع shell معطل، ولا يقبل API أوامر من المستخدم. المتغيران `VOICE_CONVERSION_ENGINE` و`VOICE_CONVERSION_COMMAND` مطلوبان؛ المحرك المسموح `rvc` أو `seedvc`. المتغيرات المدعومة بالقالب حصراً: `{input}`, `{output}`, `{pitch}`, `{reference}`, `{model}`. أي placeholder غير معروف يجعل الطلب يفشل مغلقاً بـ503. استخدم مسارات تنفيذ وأوزاناً موثوقة.

مثال قالب Seed-VC شكلي؛ طابق الأعلام مع CLI الموثوق لديك، ولا يُثبت المشروع أو الأوزان تلقائياً:

```sh
VOICE_CONVERSION_ENGINE=seedvc
VOICE_CONVERSION_COMMAND="python /opt/seedvc-adapter/infer.py --source {input} --target {reference} --output {output} --pitch {pitch}"
```

يستخدم Seed-VC المرجع الصوتي إن كان CLI المحدد يدعم التهيئة بمرجع. تختلف أعلام الإصدارات، ويجب تكييف adapter إدارياً.

RVC غالباً يعتمد checkpoint مدرباً لكل متحدث؛ ليس تحويلاً عاماً zero-shot. يلزم checkpoint مستقل تملك حق استخدامه، ويحدد الملف المرجعي `model_id` كمعرف منطقي لا كمسار. يضبط المسؤول خريطة allow-list في JSON؛ لا يقبل الخادم مساراً من العميل:

```sh
VOICE_CONVERSION_ENGINE=rvc
RVC_MODEL_DIR='{"artist-a":"/opt/models/artist-a.pth"}'
VOICE_CONVERSION_COMMAND="python /opt/rvc-adapter/infer.py --input {input} --output {output} --model {model} --pitch {pitch}"
```

يجب أن يشير كل معرف إلى checkpoint موجود. يفشل RVC مغلقاً إذا غاب المعرف أو الخريطة أو الملف. تأكد أن adapter لا يفسر أي حقل عميل كأمر أو مسار. مهلة التحويل `CONVERSION_TIMEOUT` بالثواني.

### إعداد بيئة الخادم وتشخيصها

القالب غير السري في `.env.example` يوضح أسماء متغيرات RVC فقط؛ يجب استبدال مسار adapter ومسار checkpoint بملفات مثبتة فعلًا على الخادم. لا يضم المستودع برنامج RVC أو أوزانًا أو يختار نموذج فنان نيابة عن المشغّل. لا تضع أوزانًا أو عينات صوتية أو أسرار API في Git. لخدمة محلية يمكن نسخ القالب إلى `.env` ثم تشغيل `uvicorn app:app --env-file .env` أو تحميله في shell. في Docker/Colab استخدم إعدادات البيئة أو مخزن الأسرار الخاص بالمنصة، وتأكد أن المسارات تشير إلى ملفات موجودة داخل بيئة الحاوية/الجلسة.

في RVC، يلزم `VOICE_CONVERSION_ENGINE=rvc`، وقالب `VOICE_CONVERSION_COMMAND` يشغّل adapter متوافقًا فعلًا مع نسخة RVC المثبتة، وخريطة JSON في `RVC_MODEL_DIR` تربط معرف النموذج بمسار checkpoint موجود. يجب أن يتطابق `model_id` في الملف الشخصي مع مفتاح الخريطة. `/health` يفحص التهيئة الأساسية فقط ولا يستطيع إثبات التوافق الصوتي أو سلامة checkpoint؛ راجع `/models` ثم نفّذ اختبار التكامل أدناه على الخادم نفسه.

اختبار RVC الحقيقي لا يستخدم `subprocess` وهميًا. عيّن `RVC_INTEGRATION_MODEL_ID` إلى مفتاح موجود و`RVC_INTEGRATION_INPUT` إلى ملف WAV قصير تملك حق استخدامه، ثم شغّل:

```bash
cd cloud-backend
set -a; . ./.env; set +a
python -m pytest -m integration -q
```

يتخطى CI هذا الاختبار إذا لم تُضبط بيئة/أوزان عيّنة RVC حقيقية؛ لا يُعدّ الاختبار المتخطى إثباتًا لجاهزية المحرك. اختبار نجاح المحول الوهمي منفصل لاختبار تنسيق القالب فقط.

## Demucs

ثبّت Demucs في صورة/بيئة مناسبة، وحدد أمرًا إدارياً موثوقاً في `DEMUCS_COMMAND`، باستخدام `{input}` و`{output}` فقط. مثال تقريبي:

```sh
DEMUCS_COMMAND="demucs --two-stems=vocals -o {output} {input}"
```

يتوقع adapter ملفاً باسم `vocals.*` تحت مجلد الإخراج. لا تمرر أوامر المستخدمين أو بياناتهم إلى قالب التنفيذ. تضبط المهلة عبر `DEMUCS_TIMEOUT`.

## القدرات والقيود

المؤثرات الأساسية مبنية على NumPy/SciPy: EQ ثلاثي النطاق، reverb/delay/chorus، تغيير طبقة عبر librosa اختيارياً، وتطبيع صوتي. MP3 يعتمد على ffmpeg. الملفات محدودة بـ30 دقيقة. ليس هذا mastering احترافياً أو ضماناً لجودة بعينها.

## الأمان والنشر

يمكن تفعيل بوابة مفتاح بسيطة للخادم بتعيين `API_AUTH_TOKEN`؛ عند ضبطه تتطلب كل المسارات باستثناء `/health` ترويسة `X-API-Key`. يدخل المستخدم المفتاح في التطبيق، ولا يُحفظ محليًا. من دون هذا المتغير تكون الواجهة بلا مصادقة، لذا لا تنشرها علنًا. هذا المفتاح المشترك حل أولي وليس نظام هوية/حصص متكاملًا؛ للنشر الفعلي استخدم reverse proxy بمصادقة مناسبة وحدود معدل وحصص وTLS وسجلات وتنظيف. CORS ليس بديلاً عن المصادقة؛ اضبط `CORS_ORIGINS` إلى أصول محددة. لا توجد حصص تخزين تلقائية؛ راقب `AUDIO_DATA_DIR` وأضف تنظيفاً وفق سياسة واضحة.

للنشر على Hugging Face Spaces: استخدم Docker، المنفذ 7860. قد تتطلب تكاملات Demucs/RVC موارد وصورة مخصصة. في Colab مع ngrok، الرابط عام ما لم تضف بوابة؛ استخدم للتجارب فقط ولا تضع رموزاً في مستودع عام.

ارفع فقط مواد تملكها أو لديك ترخيص صريح لمعالجتها، ولا تحوّل صوت شخص حقيقي دون موافقته. لا تستخدم النتائج للخداع أو انتحال الهوية أو الاحتيال. لا يضمن تحويل الصوت مطابقة الهوية.

## الاختبار

```bash
pytest -q
```
