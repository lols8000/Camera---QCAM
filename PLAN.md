# PLAN.md — FireRAW: Motor de Fotografia Computacional Nativo (Redmi 12 4G)

## 1. Visão Geral e Hardware-Alvo

O **FireRAW** é um aplicativo de câmera Android nativo focado em **nitidez óptica real**, **fidelidade de cores scene-referred** e **controle rigoroso de memória**, arquitetado especificamente para o **Xiaomi Redmi 12 4G (`23053RN02A` / codinome `fire`)**.

### Perfil do Hardware de Referência
| Componente | Especificação Real | Restrição de Arquitetura |
| :--- | :--- | :--- |
| **SoC** | MediaTek Helio G88 (2× Cortex-A75 + 6× Cortex-A55) | Paralelização em C++20 com pool de 4–6 threads + intrínsecos ARM64 NEON |
| **GPU** | ARM Mali-G52 MC2 (Vulkan 1.1) | Inferência NCNN com Vulkan Compute opcional e fallback automático CPU NEON |
| **RAM** | 4 GB (variante base) a 8 GB | Orçamento estrito de pico nativo ≤ 380 MB; fila de 1 job pesado por vez |
| **Sensor Principal (ID 0)** | Samsung S5KJN1 (50 MP Quad Bayer -> ~12,5 MP RAW_SENSOR: ~4080×3060 / 4080×3072 / 4096×3072) | Sem OIS; ganho analógico útil até ~ISO 3200; obturador máximo ~1/2 s |
| **Câmeras Auxiliares** | Frontal (ID 1, 8 MP), Ultrawide (ID 2, 8 MP) e Macro (ID 3, 2 MP) | IDs 2/3 podem estar ocultos de `getCameraIdList()` no firmware MIUI/HyperOS -> sonda segura controlada |
| **SDK / ABI** | `minSdk = 29` (Android 10), `compileSdk/targetSdk = 36`, ABI primária `arm64-v8a` (+ `x86_64` para emulador) | Scoped Storage via MediaStore; Foreground Service com `foregroundServiceType="dataSync"` |

---

## 2. Orçamento de Memória (Dispositivos de 4 GB de RAM)

Um frame `RAW_SENSOR` 16-bit de 4080×3072 ocupa ~25 MB. Uma rajada de 10 frames ocupa ~250 MB se mantida simultaneamente em memória. Para prevenir `OutOfMemoryError` e `LMK (Low Memory Killer)`:

1. **Fechamento imediato de `android.media.Image`:** cada frame da Camera2 é copiado em `try/finally { image.close() }` no `ImageReaderThread`, evitando esgotar o pool de buffers da HAL (`maxImages` reduzido para 4–6).
2. **Controle de Concorrência:** a fila de processamento (`ProcessingQueueManager`) processa **1 rajada pesada por vez** em segundo plano via `ForegroundService`, liberando o obturador para novas capturas sem travar a UI.
3. **Limitação Dinâmica da Rajada:** em aparelhos com `ActivityManager.MemoryInfo.totalMem <= 4.5 GB`, o teto de frames em memória simultânea é limitado a 8 frames RAW (ou streaming incremental para disco no Modo Debug).
4. **Inferência Neural em Tiles (Fase 4):** fatiamento obrigatório em tiles `192×192` ou `256×256` com overlap de `16 px` e feathering linear/cosseno, mantendo o pico de tensores NCNN abaixo de 80 MB.

---

## 3. Arquitetura do Pipeline em 4 Estágios

### Estágio A — Captura Inteligente (`com.computationalcam.camera`)
- **Camera2 API Direta** (sem abstração CameraX no pipeline de captura).
- **Rajada Primária RAW_SENSOR (6–12 frames):** subexposição controlada de `-0.3` a `-0.7 EV` conforme luminância da cena para proteger altas luzes sem clipping.
- **Fallback Automático YUV_420_888:** quando a lente não declara `REQUEST_AVAILABLE_CAPABILITIES_RAW`, captura rajada YUV forçando `EDGE_MODE_OFF`, `NOISE_REDUCTION_MODE_OFF` (ou `MINIMAL`) e curva de tons neutra.
- **Proteção Anti-Tremido (Sem OIS):** `ExposurePlanner` prioriza ISO dentro do teto analógico (≤ 3200) e limita o tempo de exposição por frame na rajada (ex.: ≤ 1/30 s em Natural 1x, até 1/4 s em Noite com rajada mais longa).
- **Sonda Segura de Lentes Auxiliares:** lê `getCameraIdList()` e permite testar `getCameraCharacteristics` e abertura controlada dos IDs `"2"`, `"3"`, `"4"` capturando exceções sem crash.

### Estágio B — Alinhamento e Fusão Multi-Frame (`app/src/main/cpp/burst/`)
- Seleção do frame de referência mais nítido por gradiente/Laplaciano em região central.
- Pirâmide multi-escala (4 níveis) com alinhamento por tiles (`32×32` / `16×16`) e refinamento sub-pixel parabólico.
- Fusão robusta estilo HDR+/MFSR com ponderação por dissimilaridade local (rejeição de ghosting/movimento) em domínio RAW Bayer antes do demosaicing.

### Estágio C — Demosaicing e Ciência de Cor Scene-Referred (`app/src/main/cpp/core/`)
- Pipeline integral em `float32` linear: subtração de `BlackLevelPattern`, normalização por `WhiteLevel`, aplicação opcional de `LensShadingMap`.
- **Demosaicing RCD (Ratio-Corrected Demosaicing)** para eliminar artefatos de zíper e moiré em diagonais finas.
- **Calibração de Cor Real:** ganhos AWB (`COLOR_CORRECTION_GAINS`) + matriz de sensor (`SENSOR_COLOR_TRANSFORM1` / `SENSOR_FORWARD_MATRIX1`) convertendo Camera RGB → XYZ D50 → Linear sRGB (D65).
- **Tone Mapping AgX:** compressão suave de altas luzes com dessaturação perceptual (evitando "efeito plástico" e preservando tons de pele).
- **Sharpening em Luminância (Y):** conversão Linear → sRGB e Unsharp Mask suave aplicado exclusivamente no canal Y (sem halos cromáticos).

### Estágio D — Motor Neural Seletivo NCNN (`app/src/main/cpp/ai/`)
- Wrapper C++ isolado carregando modelos `.param`/`.bin` de `assets/models/` ou armazenamento do app.
- Vulkan Compute habilitado com detecção de dispositivo e fallback automático para CPU ARM NEON.
- **Ativação Seletiva:**
  - Zoom Digital ≥ 2.0×: recorte central da imagem fundida + SR 2×/4×.
  - Modo Noite (ISO alto): denoiser neural leve pós-fusão.
  - Toggle manual `Hi-Res 2x`: super-resolução opcional em foto 1×.
  - Lentes auxiliares (8 MP / 2 MP): melhoria seletiva quando disponíveis.

---

## 4. Estrutura Modular do Projeto

```text
app/src/main/
├── java/
│   ├── com/example/MainActivity.kt              # Ponto de entrada Compose (namespace preservado)
│   └── com/computationalcam/
│       ├── camera/                              # Camera2Controller, ExposurePlanner, DiagnosticsProbe, Models
│       ├── pipeline/                            # NativePipelineBridge, MediaStoreSaver, ProcessingQueueManager, CaptureProcessingService
│       └── ui/                                  # ViewfinderScreen, DiagnosticsScreen, SettingsSheet, CameraViewModel
└── cpp/
    ├── CMakeLists.txt                           # Build NDK C++20 + ARM NEON
    ├── core/                                    # LinearImage, NativeBridge (Fase 1) -> RCD, ColorMatrix, AgX, Y-USM (Fase 2)
    ├── burst/                                   # BurstTypes (Fase 1) -> Sharpness, PyramidAlign, RobustMerge (Fase 3)
    ├── ai/                                      # NeuralTypes (Fase 1) -> NcnnEngine, TiledInference (Fase 4)
    └── tests/                                   # Testes unitários C++ executáveis no host (Fase 2+)
```

---

## 5. Plano de Fases Incrementais e Critérios de Validação

### FASE 1 — Fundação e Validação no Hardware *(Atual)*
- [x] Projeto Gradle + Android NDK/CMake C++20 (`libcomputationalcam.so`) com bridge JNI funcional (ABI, NEON, cores, estimador de nitidez).
- [x] Tela dedicada de **Diagnóstico Camera2** listando todos os IDs, Hardware Level, suporte RAW, resoluções RAW/YUV/JPEG, faixa de ISO/exposição, CFA, matrizes de cor e **Sonda Segura de Lentes Auxiliares (IDs 2, 3, 4)**.
- [x] Viewfinder Jetpack Compose em tela cheia com modos (`Natural 1x`, `Noite`, `Zoom SR`, `Pro Manual`), zoom (`1x–4x`), EV, toque para foco + bloqueio AE/AF, histograma leve ao vivo, toggles `DNG` / `Debug` / `Hi-Res 2x` e fila visual discreta.
- [x] Captura funcional de rajada `RAW_SENSOR` (6–12 frames) com fallback automático `YUV_420_888` (`EDGE_MODE_OFF`, `NOISE_REDUCTION_MODE_OFF`), salvando **DNG** (`DngCreator`), preview **JPEG** e **JSON de metadados** via `MediaStore` através de `ForegroundService` assíncrono.
- [x] Validação: `./gradlew assembleDebug` + `./gradlew :app:testDebugUnitTest`.

### FASE 2 — Pipeline RAW Linear + Cor Realista em C++
- Processamento de frame único RAW em C++20: Linearização (Black/White Level + Lens Shading) → RCD Demosaicing → Matriz de Cor + AWB → Tone Mapping AgX → Luminance Unsharp Mask → JPEG via Foreground Service.
- Testes unitários C++ no host validando normalização linear, ausência de zíper no RCD e monotonicidade/preservação de crominância na curva AgX.

### FASE 3 — Fusão Multi-Frame HDR+ / MFSR
- Integração da rajada completa de 6–12 frames no motor C++20 com seleção de frame base por gradiente, alinhamento piramidal por tiles com refinamento sub-pixel, fusão robusta com rejeição de ghosting e otimização ARM64 NEON dentro do orçamento de 4 GB de RAM.
- Teste sintético C++ no host com frames deslocados + ruído gaussiano/Poisson comprovando ganho real de SNR e erro sub-pixel.

### FASE 4 — Motor Neural NCNN + Zoom SR + Modo Noite
- Integração da biblioteca NCNN (`arm64-v8a`, Vulkan + fallback CPU NEON) com inferência em tiles + overlap/blending.
- Regras de ativação seletiva (Zoom ≥ 2×, Noite, Hi-Res 2×, lentes auxiliares).
- Script `tools/fetch_models.py` documentando download e conversão de modelos leves (QuickSRNet / Real-ESRGAN Compact / ESPCN em FP16/INT8) para `assets/models/`.
