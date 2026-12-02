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
   - `ArRenderer.release()` (fecha a sessão) só pode ser chamado depois de `onPause()` (ex.: `Activity.onDestroy`).

4. **Edge-to-Edge Obrigatório (One UI 9):**
   - Todos os elementos interativos superiores e inferiores em `OpenRulerScreen.kt` devem respeitar `WindowInsets.statusBars` e `WindowInsets.navigationBars`.

5. **Lanterna (Torch) sem Crash:**
   - `com.google.ar.core.Config` não possui `FlashMode` no SDK Android. O controle de lanterna usa `CameraManager.setTorchMode` protegido por `try/catch` para evitar falhas de `CAMERA_IN_USE`.

6. **Build em Nuvem (GitHub Actions) e Local:**
   - `gradle-wrapper.jar` não é versionado. O workflow `.github/workflows/build-apk.yml` instala o Gradle 8.11.1 e publica `OpenRuler-S25Ultra.apk` na release `latest-apk` (a tag é movida para o commit do build).
   - Build local: abrir a pasta no Android Studio e usar *Build > Build APK(s)*, ou `gradle assembleDebug`. O APK sai em `app/build/outputs/apk/debug/app-debug.apk`.

7. **Assinatura Estável do APK de Debug:**
   - `keystore/openruler-debug.keystore.b64` (keystore de debug em Base64, senha pública `android`) é decodificada em `app/openruler-debug.keystore` por `app/build.gradle.kts` quando o arquivo não existe (build local) e também pelo passo "Restore stable debug keystore" do workflow.
   - Isso garante a MESMA assinatura em builds locais e do GitHub Actions: o Android só aceita instalar um APK por cima de outro se a assinatura for igual. Não remover o arquivo `.b64`, o bloco de decodificação no Gradle nem o passo do workflow.
   - É uma chave de teste: não usar para publicação em loja. `app/openruler-debug.keystore` está no `.gitignore`.
   - `versionCode` = número da execução do workflow (`-PappVersionCode`); em build local o padrão é 1. Para atualizar por cima de um APK instalado pelo Actions, o build local precisa de `versionCode` maior (`gradle assembleDebug -PappVersionCode=<n>`) ou o app deve ser desinstalado antes.

8. **Precisão da Medição (não regredir):**
   - Hit-test: `ArRenderer.performBestHitTest` respeita a ordem de distância (oclusão por profundidade) e prefere plano consolidado quando ele está a menos de 3 cm do resultado mais próximo. `DepthPoint` é aceito como fallback.
   - Mira: filtro adaptativo (`SMOOTH_ALPHA_*`) e média com amostras vizinhas apenas para pontos de profundidade.
   - Fixação do ponto: `stabilizedReticlePosition()` usa a média da mira parada ANTES do tremor do toque (janela de 450 ms a 130 ms antes do toque); se a mira estava em movimento (> 1 cm de dispersão), usa a posição atual.
   - Âncoras são criadas no `Trackable` do hit quando possível (acompanham o refinamento do plano), com fallback para a sessão.
   - Calibração de escala: fator persistido em `AppSettings.calibrationFactor` (faixa 0,80–1,25), aplicado a distâncias e (ao quadrado) a áreas. Ângulos não são afetados.
   - Faixa de distância sugerida (`MeasurementEngine.MIN_RELIABLE_DISTANCE_M` / `MAX_RELIABLE_DISTANCE_M`) é heurística e precisa ser validada em campo com trena de referência.

9. **Testes Unitários:**
   - A lógica pura (distância, área, ângulo, altura vertical, nível digital, calibração, estabilização) fica em `MeasurementEngine.kt` e é coberta por `app/src/test/.../MeasurementEngineTest.kt`.
   - O workflow executa `gradle testDebugUnitTest` antes do build (resultado publicado como artefato `unit-test-report`). Local: `gradle testDebugUnitTest`. Ao alterar fórmulas, atualizar os testes.
