# استوديو الصوت العربي

تطبيق Android عربي باتجاه RTL لتسجيل الصوت، إعداد ملفات الأداء الصوتي، ضبط المؤثرات، ورفع الجلسات إلى FastAPI لمعالجة صوتية سحابية ثم تنزيل المزيج النهائي. يتكون المستودع من تطبيق Android في `android-app/` وخادم API في `cloud-backend/` ودفتر Colab.

## المتطلبات

- Android Studio حديث مع JDK 17؛ Gradle Wrapper موجود في مجلد التطبيق. الإعداد يستهدف `compileSdk/targetSdk 35` ويدعم `minSdk 26`.
- Python 3.10+ وFFmpeg للخادم. التشغيل المحلي اختياري، ويمكن استخدام Google Colab للتجربة.
- المعالجة بنماذج فصل المصادر أو تحويل الصوت تحتاج إلى أوزان/نقاط تحقق مناسبة، واعتماديات النموذج وموارد GPU؛ هذه الملفات الكبيرة غير مضمنة في Git.

## تشغيل الخادم

```bash
cd cloud-backend
python -m venv .venv
source .venv/bin/activate
pip install -r requirements.txt
export API_AUTH_TOKEN="ضع-رمزًا-عشوائيًا-طويلًا-هنا"
uvicorn app:app --host 127.0.0.1 --port 8000
```

إذا عُيّن `API_AUTH_TOKEN`، تتطلب طلبات API المفتاح في ترويسة `X-API-Key`. إذا لم يُعيّن، تكون المصادقة معطلة، لذا لا تعرض الخادم على الإنترنت دون ضبطه. احمِ رابط ngrok ولا تسجل الأسرار أو تودعها في GitHub. تفاصيل الإعداد والتكامل في [`cloud-backend/README.md`](cloud-backend/README.md).

## Colab

افتح `cloud-backend/Google_Colab_Server.ipynb` في Colab، وأضف سرّي `NGROK_AUTHTOKEN` و`API_AUTH_TOKEN` إلى Colab Secrets، ثم شغّل الخلايا وارفع `app.py` و`dsp_mastering.py`. استخدم قيمة `API_AUTH_TOKEN` نفسها في إعداد الخادم داخل التطبيق. جلسة Colab مجانية مؤقتة وقد تنقطع؛ لا تضمن توفر GPU أو مدة تشغيل ثابتة.

## النماذج وحدود الوظائف

- مسارات API للتسجيل والرفع والرندر وDSP تعمل دون أوزان تعلم عميق عند توفر المتطلبات اللازمة.
- فصل الغناء (Demucs/BS-RoFormer) يتطلب تثبيت المحول والأوزان المناسبة. وجود endpoint وحده لا يعني أن النموذج مجهز.
- تحويل الصوت (RVC/Seed-VC) يتطلب محولًا فعليًا متوافقًا، نموذجًا مرخصًا معرفًا في إعدادات الخادم، واعتماديات/موارد تشغيل مناسبة. فهرس النماذج لا يكشف مساراتها المحلية.
- لا تتضمن المستودع أوزانًا جاهزة ولا يضمن التحويل تطابق هوية صوتية. استخدم صوتك أو صوتًا لديك إذن صريح باستخدامه، والتزم بتراخيص النماذج والأوزان.

## الاختبارات وبناء Android

```bash
cd cloud-backend
python -m pytest -q
```

يشغّل GitHub Actions في `.github/workflows/build-apk.yml` اختبارات Backend ويبني التطبيق ويرفع APK كأثر وينشره في GitHub Release. APK الموجود في `downloaded-apk/` نسخة محلية فقط؛ تحقق من تطابق Release مع commit المطلوب قبل اعتباره حديثًا.
