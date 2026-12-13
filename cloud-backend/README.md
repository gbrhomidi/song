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

الأوامر قوالب يضبطها مسؤول الخادم فقط. تنفذ كوسائط argv مع shell معطل، ولا يقبل API أوامر من المستخدم. المتغيران `VOICE_CONVERSION_ENGINE` و`VOICE_CONVERSION_COMMAND` مطلوبان؛ المحرك المسموح `rvc` أو `seedvc`. المتغيرات المدعومة بالقالب حصراً: `{input}`, `{output}`, `{pitch}`, `{reference}`, `{model}`, `{index}`. أي placeholder غير معروف يجعل الطلب يفشل مغلقاً بـ503. استخدم مسارات تنفيذ وأوزاناً موثوقة.

مثال قالب Seed-VC شكلي؛ طابق الأعلام مع CLI الموثوق لديك، ولا يُثبت المشروع أو الأوزان تلقائياً:

```sh
VOICE_CONVERSION_ENGINE=seedvc
VOICE_CONVERSION_COMMAND="python /opt/seedvc-adapter/infer.py --source {input} --target {reference} --output {output} --pitch {pitch}"
```

يستخدم Seed-VC المرجع الصوتي إن كان CLI المحدد يدعم التهيئة بمرجع. تختلف أعلام الإصدارات، ويجب تكييف adapter إدارياً.

أُضيف `rvc_applio_adapter.py` كموصل فعلي إلى واجهة Applio CLI؛ لا يقوم بمحاكاة التحويل ولا يحمل أوزاناً. يدعم Applio 3.7.2، ويمرر الإدخال/الإخراج وطبقة الصوت وطريقة F0 ومزج index والحماية، ثم يتحقق من WAV الناتج. يفصل بيئة Applio الثقيلة عن FastAPI. تُثبت نسخة المحرك حسب دليل Applio الرسمي، ويحدد المسؤول جذر Applio ومفسر Python المستخدم:

```sh
git clone --depth 1 --branch 3.7.2 https://github.com/IAHispano/Applio.git /opt/Applio
# نفّذ تعليمات تثبيت Linux/Colab الرسمية في بيئة Applio المنفصلة.
python rvc_applio_adapter.py --check
```

بعد تثبيت المحرك، عيّن إعدادات البيئة في `.env.example`. يربط `RVC_MODEL_DIR` معرف النموذج إلى checkpoint حقيقي؛ يمكن استخدام نص مسار بسيط أو كائن يحوي `path` و`index`:

```sh
VOICE_CONVERSION_ENGINE=rvc
RVC_APPLIO_ROOT=/opt/Applio
RVC_APPLIO_PYTHON=/opt/Applio/.venv/bin/python
RVC_MODEL_DIR='{"voice-a":{"path":"/opt/models/voice-a.pth","index":"/opt/models/voice-a.index"}}'
VOICE_CONVERSION_COMMAND="python /app/rvc_applio_adapter.py --input {input} --output {output} --model {model} --index {index} --pitch {pitch}"
```

يجب أن يشير كل معرف إلى checkpoint inference بصيغة `.pth` موجود ومصرح باستخدامه. ملف `.index` اختياري لكنه يحسن الاسترجاع؛ إن لم يحدد داخل الخريطة يبحث المحول عن ملف مطابق بجانب checkpoint أو تحت `RVC_INDEX_DIR`. يدعم التطبيق أيضاً صيغة الخرائط القديمة التي تربط المعرف مباشرة بمسار `.pth`. لا يمرر التطبيق مساراً يختاره العميل، ولا يحمّل checkpoint تلقائياً. إعدادات الجودة `RVC_F0_METHOD`, `RVC_INDEX_RATE`, `RVC_VOLUME_ENVELOPE`, و`RVC_PROTECT` موضحة في `.env.example`. مهلة التحويل `CONVERSION_TIMEOUT` بالثواني.

### إعداد بيئة الخادم وتشخيصها

القالب غير السري في `.env.example` يوضح إعدادات التشغيل؛ يجب تثبيت Applio على الخادم ووضع checkpoint مصرح به على قرصه. لا يضم المستودع برنامج Applio أو أوزان متحدثين، ولا يختار نموذج فنان. لا تضع أوزاناً أو عينات صوتية أو أسرار API في Git. صورة Backend Docker تبقى خفيفة؛ شغّل Applio في virtualenv على المضيف أو اربط بيئته وأوزانه داخل الحاوية عبر volumes بحيث تصبح المسارات في القالب مرئية للعملية نفسها. في Colab، راجع [دليل Applio الرسمي للتثبيت والسحابة](https://docs.applio.org/getting-started/cloud-guides/)؛ يجب تشغيل الخلايا في جلسة Colab فعلية لتثبيت الاعتماديات، ولا تستمر الجلسة أو ملفاتها بعد انتهائها إلا إذا حُفظت في تخزين دائم.

في RVC، يلزم `VOICE_CONVERSION_ENGINE=rvc`، وApplio runtime، وخريطة JSON في `RVC_MODEL_DIR` تربط معرف النموذج بمسار checkpoint موجود. يجب أن يتطابق `model_id` في الملف الشخصي مع مفتاح الخريطة. `/health` يعرض `rvc_applio_available` وفحصاً أساسياً للملفات/الأمر؛ لا يثبت ذلك نجاح inference. نفّذ `python rvc_applio_adapter.py --check` ثم اختبار التكامل أدناه على الخادم نفسه؛ فقط تحويل حقيقي ناجح يجعل `conversion_runtime_verified` صحيحاً.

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
