# AutoPianoAndroid (纯 Kotlin 安卓版)

由 PC 版 `engine.py` + `overlay.py` 完整迁移至纯 Kotlin + Android 原生无障碍多指触控，支持 **原神（3排 21键 / 2排 14键）** 与 **光遇（3×5 15键）**。

## 目录结构
- `engine/KeymapPreset.kt`：原神 3×7 / 2×7 与光遇 3×5 键位预设。
- `engine/JianpuParser.kt` & `engine/MidiParser.kt`：纯 Kotlin 简谱与 MIDI 解析、七调式兼容移调、副歌分段自动转调、半音防连击与三和弦协和自然化、高潮防跳水八度 DP、前奏/间奏声部接管与伴奏让位。
- `engine/EventBuilder.kt` & `engine/PianoPlayer.kt`：同键和弦合并保护、自适应和弦微琶音、长按延音模式、拍点对齐长音续奏与多指防抢断调度。
- `service/AutoPianoAccessibilityService.kt`：Android 8.0+ 无障碍 `dispatchGesture` 多指带延迟触控注入。
- `service/CalibrationOverlay.kt`：全屏拖拽式网格坐标校准器（拖动左上/右下角圆环对准游戏首尾琴键即可）。
- `service/OverlayService.kt`：不抢焦点的悬浮球与控制面板（支持本地曲库、`±10s` 快进退、倍速、循环、和弦琶音、长按延音、长音补奏、只弹旋律及配置记忆）。

## 编译与使用步骤
1. 用 **Android Studio** 打开 `AutoPianoAndroid` 根目录，等待 Gradle 同步完成（需 `compileSdk 34` / `minSdk 26`）。
2. 连接手机或点击 `Build -> Build APK(s)` 生成安装包并安装。
3. 打开 App，依次开启 **悬浮窗权限** 与 **无障碍服务（自动弹琴）**。
4. 点击 **打开悬浮控制面板**，切到原神或光遇并打开琴界面，点击悬浮窗 **校准点位** 拖动左上/右下圆环对准首尾琴键后保存。
5. 在本地曲库导入 TXT、MIDI 或 FLAC，加载后从悬浮面板开始演奏。

## 1.3.0 演奏与导入

- MIDI 和弦保留原始起音差。齐奏展开时以主旋律对拍，纯旋律模式保留短休止。踏板遇同音重弹时截止，首个变速标记前按 120 BPM 计算。
- 长按默认开启。同一音可以跨多个 Android 手势继续保持；连奏时保留各手指独立的抬起时间。系统手势按毫秒调度，实际响应取决于设备和游戏。
- 悬浮面板的「试音」会按当前乐器的音域生成 70 BPM 上行音阶。六档倍速、循环、长音补奏和和弦琶音可在面板调整。
- 「键盘与切换应用设置」支持外接键盘 F5–F10 分配、Esc 暂停和方向键前后 10 秒。默认播放、停止、循环和面板分别为 F9、F10、F7、F8。切换前台应用时暂停，可选择回到游戏后自动继续。Android 无障碍手势作用于当前屏幕。
- FLAC 导入在本机解码并提取单声部旋律，适合清晰的人声或单音乐器。转换成功后以「原文件名_旋律.mid」加入曲库，可取消导入。复杂混音的转谱效果取决于主音可辨识度。
- 使用 JDK 17 执行 `./gradlew app:testDebugUnitTest app:assembleDebug`。回归测试包含桌面参考时间线、跨手势延音与 PCM 旋律提取。
