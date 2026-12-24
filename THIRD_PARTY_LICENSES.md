# Third-Party Open-Source Licenses / 第三方开源组件许可与版权声明

Rotateyes itself is licensed under the **[GNU General Public License v3.0 (`GPL-3.0-only`)](LICENSE)** (`Copyright (C) 2026 Zack2006`).

This file lists all third-party open-source libraries, models, and tools used by Rotateyes together with their upstream licenses, copyright notices, and GPL-3.0 compatibility status.

---

## Summary & GPL-3.0 Compatibility Matrix / 组件总览与 GPL-3.0 兼容性

| Component / 组件 | Version / 版本 | Scope / 使用范围 | License (SPDX) | GPL-3.0 Compatible / 兼容性 |
| :--- | :--- | :--- | :--- | :---: |
| [OpenCV Zoo YuNet](https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet) | FP16 PNNX (`yunet.ncnn.*`) | Bundled on-device model (`assets/models/`) | `MIT` | ✅ Compatible |
| [Tencent ncnn](https://github.com/Tencent/ncnn) | `20261020` Android prebuilt | Statically linked native library (`librotateyes_vision.so`) | `BSD-3-Clause` (+ internal `Zlib` / `BSD-2-Clause` notices) | ✅ Compatible |
| [Google MediaPipe BlazeFace & FaceMesh](https://github.com/google-ai-edge/mediapipe) | Short-Range & 478-pt (`*.tflite`) | Bundled on-device models (`assets/models/`) | `Apache-2.0` | ✅ Compatible |
| [Google LiteRT](https://github.com/google-ai-edge/LiteRT) | `1.4.2` (`litert`, `litert-api`) | Runtime offline inference library (zero GMS) | `Apache-2.0` | ✅ Compatible |
| [AndroidX / Jetpack Compose / Material 3](https://developer.android.com/jetpack/androidx) | BOM `2024.10.01`, Core `1.15.0`, DataStore `1.1.1` | Runtime Android UI & platform libraries | `Apache-2.0` | ✅ Compatible |
| [Kotlin Stdlib & Coroutines](https://github.com/JetBrains/kotlin) | Kotlin `2.0.21`, Coroutines `1.9.0` | Runtime language & concurrency libraries | `Apache-2.0` | ✅ Compatible |
| [Square Okio](https://github.com/square/okio) | `3.4.0` (transitive via DataStore) | Runtime I/O dependency | `Apache-2.0` | ✅ Compatible |
| [Google Guava ListenableFuture](https://github.com/google/guava) | `1.0` (transitive via AndroidX) | Runtime stub dependency | `Apache-2.0` | ✅ Compatible |
| [Gradle Wrapper](https://gradle.org/) | `8.10.2` | Build tool only (not packaged in APK) | `Apache-2.0` | ✅ Compatible |
| [JUnit 4](https://junit.org/junit4/) | `4.13.2` | Unit tests only (`testImplementation`, not packaged in APK) | `EPL-1.0` | ✅ Test-only (not shipped) |

> **Compatibility note**: Per the Free Software Foundation's license compatibility guidelines, `MIT`, `BSD-3-Clause`, `BSD-2-Clause`, `Zlib`, and `Apache-2.0` are all compatible with `GPL-3.0`. `JUnit 4` (`EPL-1.0`) is strictly a host-side test dependency and is never compiled into or distributed inside any APK.

---

## 1. OpenCV Zoo YuNet (`MIT`)

- **Upstream**: <https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet>
- **Files**: `app/src/main/assets/models/yunet.ncnn.param`, `app/src/main/assets/models/yunet.ncnn.bin` (converted to dynamic-shape FP16 ncnn format)

```text
MIT License

Copyright (c) 2020 Shiqi Yu <shiqi.yu@gmail.com>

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

---

## 2. Tencent ncnn (`BSD-3-Clause`, plus bundled `Zlib` / `BSD-2-Clause` notices)

- **Upstream**: <https://github.com/Tencent/ncnn>
- **Integration**: Downloaded & SHA-256 verified by `scripts/fetch_ncnn.sh` (`ncnn-20261020-android`), statically linked into `librotateyes_vision.so`.

```text
Tencent is pleased to support the open source community by making ncnn available.
Copyright (C) 2017 Tencent. All rights reserved.

BSD 3-Clause License

Redistribution and use in source and binary forms, with or without modification,
are permitted provided that the following conditions are met:

1. Redistributions of source code must retain the above copyright notice, this
   list of conditions and the following disclaimer.
2. Redistributions in binary form must reproduce the above copyright notice,
   this list of conditions and the following disclaimer in the documentation
   and/or other materials provided with the distribution.
3. Neither the name of Tencent nor the names of its contributors may be used to
   endorse or promote products derived from this software without specific prior
   written permission.

THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS" AND
ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE IMPLIED
WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE FOR
ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL DAMAGES
(INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR SERVICES;
LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER CAUSED AND ON
ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY, OR TORT
(INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE OF THIS
SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
```

### Upstream sub-component notices included in Tencent ncnn

- **zlib License**:
  - `neon_mathfun.h` — Copyright (C) 2011 Julien Pommier (Tencent Modifications Copyright (C) 2017 Tencent)
  - `sse_mathfun.h` — Copyright (C) 2007 Julien Pommier (Tencent Modifications Copyright (C) 2017 Tencent)
  - `avx_mathfun.h` — Copyright (C) 2012 Giovanni Garberoglio, Interdisciplinary Laboratory for Computational Science (LISC), Fondazione Bruno Kessler and University of Trento (Tencent Modifications Copyright (C) 2017 Tencent)
- **BSD 2-Clause License** (source distribution notices):
  - `squeezenet 1.1` — Copyright (c) 2016 Forrest N. Iandola, Matthew W. Moskewicz, Khalid Ashraf, Song Han, William J. Dally, Kurt Keutzer
  - `caffe.proto` — Copyright (c) 2014-2017 The Regents of the University of California (Regents) and contributors
- **BSD 3-Clause License**:
  - `android.toolchain.cmake` — Copyright (c) 2010-2011 Ethan Rublee; Copyright (c) 2011-2014 Andrey Kamaev

---

## 3. Apache License 2.0 Components (`Apache-2.0`)

The following bundled models, runtime libraries, and build tools are licensed under the **Apache License, Version 2.0**:

- **Google MediaPipe BlazeFace Short-Range & FaceMesh (478-pt)** (`app/src/main/assets/models/blaze_face_short_range.tflite`, `app/src/main/assets/models/face_landmarks_detector.tflite`) — Copyright Google LLC (<https://github.com/google-ai-edge/mediapipe>)
- **Google LiteRT** (`com.google.ai.edge.litert:litert`, `litert-api`) — Copyright Google LLC (<https://github.com/google-ai-edge/LiteRT>)
- **AndroidX, Jetpack Compose & Material 3** (`androidx.*`) — Copyright The Android Open Source Project (<https://developer.android.com/jetpack/androidx>)
- **Kotlin Standard Library & Kotlinx Coroutines** (`org.jetbrains.kotlin.*`, `org.jetbrains.kotlinx.*`, `org.jetbrains:annotations`) — Copyright JetBrains s.r.o. and Kotlin Programming Language contributors (<https://github.com/JetBrains/kotlin>)
- **Square Okio** (`com.squareup.okio:okio`) — Copyright Square, Inc. (<https://github.com/square/okio>)
- **Google Guava ListenableFuture** (`com.google.guava:listenablefuture`) — Copyright The Guava Authors (<https://github.com/google/guava>)
- **Gradle Wrapper** (`gradlew`, `gradlew.bat`, `gradle/wrapper/*`) — Copyright Gradle Inc. (<https://gradle.org/>)

```text
Licensed under the Apache License, Version 2.0 (the "License");
you may not use this file except in compliance with the License.
You may obtain a copy of the License at

    https://www.apache.org/licenses/LICENSE-2.0

Unless required by applicable law or agreed to in writing, software
distributed under the License is distributed on an "AS IS" BASIS,
WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
See the License for the specific language governing permissions and
limitations under the License.
```

---

## 4. Test-Only Dependencies (Not Distributed in APK)

- **JUnit 4** (`junit:junit:4.13.2`) — Licensed under the **Eclipse Public License 1.0 (`EPL-1.0`)**, <https://junit.org/junit4/>. Used exclusively for host-side JVM unit tests (`testImplementation`) and never included in any compiled APK.
