# OpenRuler — Diretrizes Técnicas (Galaxy S25 Ultra / One UI 9)

Este projeto é uma fita métrica espacial em Realidade Aumentada (Kotlin + Jetpack Compose + Google ARCore + OpenGL ES 2.0) otimizada para o **Samsung Galaxy S25 Ultra** rodando **One UI 9 (Android 17)**.

## Regras Obrigatórias para Qualquer Alteração (Jules / Agentes / Devs)

1. **Alinhamento de Páginas de 16 KB (Android 15+ / 17):**
   - Manter `packaging { jniLibs { useLegacyPackaging = false } }` em `app/build.gradle.kts`.
   - Não adicionar bibliotecas nativas antigas (ex: antigo Sceneform) que quebrem compatibilidade com páginas de memória de 16 KB.

2. **Trava na Lente Traseira Primária (S25 Ultra):**
   - O S25 Ultra não possui sensor LiDAR/ToF e tende a trocar automaticamente para a lente ultrawide macro abaixo de 20 cm no app nativo.
   - Em `ArRenderer.configureSessionForS25Ultra`, manter o `CameraConfigFilter` travado na câmera traseira primária (`FacingDirection.BACK`) com `FocusMode.AUTO` e `DepthMode.AUTOMATIC` (quando suportado).

3. **Ciclo de Vida Seguro ARCore + GLSurfaceView:**
   - Em `onPause()`: sempre pausar `glSurfaceView` **antes** de `session.pause()`.
   - Em `onResume()`: sempre chamar `session.resume()` **antes** de `glSurfaceView.onResume()`.

4. **Edge-to-Edge Obrigatório (One UI 9):**
   - Todos os elementos interativos superiores e inferiores em `OpenRulerScreen.kt` devem respeitar `WindowInsets.statusBars` e `WindowInsets.navigationBars`.

5. **Lanterna (Torch) sem Crash:**
   - `com.google.ar.core.Config` não possui `FlashMode` no SDK Android. O controle de lanterna usa `CameraManager.setTorchMode` protegido por `try/catch` para evitar falhas de `CAMERA_IN_USE`.

6. **Build em Nuvem (GitHub Actions):**
   - Não depender de binários locais (`gradle-wrapper.jar` não é versionado). O workflow `.github/workflows/build-apk.yml` instala o Gradle 8.11.1 e publica `OpenRuler-S25Ultra.apk` na release `latest-apk`.
