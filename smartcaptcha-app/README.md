# SmartCaptcha Android App (APK) — Dual SDK (Unity Ads + Start.io)

## Dual-SDK Highest Revenue Setup
Is Android project me **Dual Rewarded Video Mediation Waterfall** built-in hai:
1. **Tier 1 — Unity Ads SDK (`4.12.5`):** Highest eCPM Rewarded Video (`Rewarded_Android` -> `Interstitial_Android`).
   - **Store Trick (₹0 Kharch):** Google Play Console ($25 fee) lena zaroori nahi! **Amazon Appstore, Samsung Galaxy Store, ya Indus Appstore (PhonePe)** bilkul **FREE (₹0)** hain — wahan app list karke apna Unity Game ID activate kar sakte hain.
2. **Tier 2 — Start.io (StartApp) SDK (`5.1.0`):** **Bina kisi App Store ke**, sidha website se download kiye hue APK par bhi 100% ads & rewarded video chalata hai.
3. **Tier 3 — WebView VAST Video & Sponsor Direct Link:** Agar kabhi native SDK fill na mile to automatically website ka VAST Video / Watch Video Bonus modal fallback chalta hai.

## Phone Se 2 Minute Me Signed `.apk` Kaise Banayein (Bina Laptop / Android Studio Ke)
1. GitHub par ek naya public repo banayein: **`smartcaptcha-app`** (https://github.com/new).
2. `public/downloads/android-app/` ke saare files (including `.github/workflows/build-apk.yml`) us repo me upload kar dein.
   - `app/build.gradle.kts` me `startio_app_id` (aur agar Unity setup kiya ho to `unity_game_id`) me apna ID daal dein.
   - Placeholder `"000000000"` rakhne par bhi APK crash nahi hota, safely Web VAST Video par fall back karta hai.
3. GitHub repo ke **Actions** tab me jayein — **"Build SmartCaptcha Signed APK"** workflow automatic chalega aur 2 minute me **Releases** me **`SmartCaptcha.apk`** ready kar dega!
4. Release ka direct link copy karein:
   `https://github.com/aytechnical3-ai/smartcaptcha-app/releases/latest/download/SmartCaptcha.apk`
5. Ye URL **Admin Panel -> Ads & Revenue -> Android App Download URL (.apk)** me paste karke **Save** dabayein.
   - APK GitHub CDN se download hoga, isliye **aapke VPS server (`13.206.72.86`) par ZERO load aayega!**
