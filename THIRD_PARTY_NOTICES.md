# Third-Party Notices

This application incorporates or adapts the following third-party software components.

---

## 1. Mozilla GeckoView

- **Coordinate**: `org.mozilla.geckoview:geckoview:138.0.20250517143237`
- **Repository**: `https://maven.mozilla.org/maven2/`
- **License**: Mozilla Public License 2.0 (MPL 2.0) — https://www.mozilla.org/MPL/2.0/
- **Corresponding Upstream Source Revision**:
  `https://hg.mozilla.org/releases/mozilla-release/rev/e97029d1cfe43158c31e2a365091c8fd0632ac5e`

This application redistributes the unmodified Mozilla GeckoView AAR binary from Mozilla's official Maven repository. Application code in this repository does not modify Mozilla GeckoView source files. Mozilla and Firefox trademarks belong to Mozilla Foundation / Mozilla Corporation. This application is not an official Mozilla product.

---

## 2. PG Proxy (Built-in GeckoView Extension & Playground Readiness Bridge Reference)

- **Repository**: `https://github.com/print-yuhuan/PG-Proxy`
- **Reference Commit**: `648897ee850eb6f940d761a91ab841ac3a6acd05`
- **Adapted Files**:
  - `app/src/main/assets/aistudio-login/manifest.json`
  - `app/src/main/assets/aistudio-login/background.js`
  - `app/src/main/assets/aistudio-login/page-ready.js`
  - `app/src/main/java/com/aistudio/proxyhelper/login/AiStudioLoginActivity.kt`
  - `app/src/main/java/com/aistudio/proxyhelper/login/AiStudioLoginSession.kt`
- **License**: MIT License

```text
MIT License

Copyright (c) 2025 欤歡
Copyright (c) 2026 print-yuhuan and PG Proxy contributors

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
