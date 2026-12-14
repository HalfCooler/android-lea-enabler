# android-lea-enabler

**免 Root，仅用 ADB（或 Shizuku / UID 2000）在隐藏了开关的 Android / HyperOS 设备上启用第三方耳机的 Bluetooth LE Audio (LC3)。**

No-Root ADB / Shizuku CLI tool to unlock Bluetooth LE Audio (LC3) for third-party earbuds (e.g., Sony **WF-1000XM6**, **INZONE H9 II**) on Android / Xiaomi HyperOS devices where the system UI hides the LE Audio toggle or defaults to Classic BR/EDR pairing.

其他 Android 再发行版未做尝试（无设备），但是你也可以直接尝试（按理说，AOSP 是一致的）。如果遇到兼容性问题，可以发 Issue 或者直接让 AI 大人提 PR。以下由 Gemini 4 Neon 生成。

---

## 为什么需要这个工具？

在部分 Android 定制系统（如 Xiaomi HyperOS）上，第三方支持 LE Audio 的双模耳机经常遇到**两道卡点**：

1. **配对层卡点（以 Sony WF-1000XM6 为例）**  
   耳机在 LE Audio（低延迟）模式下要求 **LE-First 配对**：它在 BLE 5.0 扩展广播（Extended Advertising）中完整广播了 `0x184E` (ASCS) / `0x184F` (PACS/BASS) / `0x1853` (CAS) / `0x1855` (TMAS) / `0x1858` (GMAS)，但在经典蓝牙（BR/EDR）侧主动上报 `SC_Host=0, SC_Controller=0`。  
   系统蓝牙设置页点击配对时默认发起了经典蓝牙 `HCI_Create_Connection`，导致无法触发 CTKD（跨传输密钥派生），永远拿不到 `0x184E` UUID，耳机随即退回 LDAC。
2. **策略与 UI 层卡点（适用于 WF-1000XM6、INZONE H9 II 等）**  
   AOSP 默认白名单 `LE_AUDIO_DEFAULT_ALLOW_DEVICES` 仅包含极少数纯 LE Audio 设备（如 `INZONE Buds`），因此系统将第三方双模耳机的 `LE_AUDIO` / `CSIP` / `VCP` 策略默认置为 `0`（`FORBIDDEN`）。而部分厂商蓝牙详情页又隐藏了第三方耳机的「LE 音频」开关（例如同时要求 `CoD 0x4000 && UUID 0x184E`），导致用户无法在 UI 中开启。

`android-lea-enabler` 利用 `com.android.shell`（UID 2000）自带的 `android.permission.BLUETOOTH_PRIVILEGED` 权限，绕过上述两道限制：

- `bond-le <MAC>`：直接调用 `BluetoothDevice.createBond(TRANSPORT_LE)`，强制走 LE 通道配对并触发 GATT 服务发现，拿到完整的 `184E`/`184F`/`1846` UUID（并自动联动 CSIP 双耳）。
- `to-lea <MAC|名称>` / `to-classic <MAC|名称>`：原子化切换 `LE_AUDIO / CSIP / VCP` 与 `A2DP / HFP` 连接策略，在 **LE Audio (LC3)** 与 **Classic Audio (LDAC/AAC/SBC)** 之间自由切换。

---

## 已验证环境

| 手机 | 系统 | 耳机 | 结果 |
| --- | --- | --- | --- |
| Xiaomi (`popsicle`) | Android 17 / HyperOS 4.0.8.0（免 Root） | Sony **WF-1000XM6** | ✅ `bond-le` + `to-lea` 双耳 CSIP Group 激活，ADSP 硬件卸载 LC3 48kHz |
| Xiaomi (`popsicle`) | Android 17 / HyperOS 4.0.8.0（免 Root） | Sony **INZONE H9 II** | ✅ 已自带双模 SC 与 `184E`，可直接 `to-lea` |

---

## 快速开始

### 1. 环境准备

- JDK 17+（`javac`）
- Android SDK（任意 `platforms/android-33+` 与 `build-tools` 中的 `d8`）
- `adb` 已连接手机并开启 USB 调试

### 2. 编译并推送到手机

Windows (PowerShell):

```powershell
.\scripts\build.ps1
```

macOS / Linux:

```bash
./scripts/build.sh
```

脚本会自动编译 `src/LeaEnabler.java`、用 `d8` 打包为 `/data/local/tmp/lea_enabler.jar`，并设置 `chmod 444`（满足 Android 14+ 只读动态代码加载要求）。

### 3. 常用命令

#### 1 查看所有已配对设备的 LE Audio 诊断信息

```bash
adb shell "CLASSPATH=/data/local/tmp/lea_enabler.jar app_process64 /system/bin LeaEnabler list"
```

#### 2 强制走 LE 通道配对（针对 `LE UUID: (none)` 的 LE-First 耳机，如 WF-1000XM6）

1. 在耳机 App（如 Sound Connect）中切到「低延迟 / LE Audio 优先」并等耳机重启；
2. 在系统蓝牙中取消该耳机配对；
3. 让耳机进入配对模式（蓝灯双闪），**不要在系统蓝牙设置里点配对**；
4. 运行：

```bash
adb shell "CLASSPATH=/data/local/tmp/lea_enabler.jar app_process64 /system/bin LeaEnabler bond-le 58:18:62:8C:8A:B4"
```

手机弹出配对确认框时点「配对」即可。

#### 一键切换到 LE Audio (LC3)

```bash
adb shell "CLASSPATH=/data/local/tmp/lea_enabler.jar app_process64 /system/bin LeaEnabler to-lea WF-1000XM6"
```

也可以直接传 MAC 地址或名称关键字（如 `INZONE`）。

#### 一键切回经典蓝牙（LDAC / AAC / SBC）

```bash
adb shell "CLASSPATH=/data/local/tmp/lea_enabler.jar app_process64 /system/bin LeaEnabler to-classic WF-1000XM6"
```

或者在耳机对应的系统蓝牙详情页中手动打开「媒体音频」和「通话音频」开关（强制走兼容通道）

---

## 附带工具：`tools/parse_btsnoop.py`

如果你想诊断其他耳机在配对时到底有没有广播 LE Audio、或者 BR/EDR 侧有没有开 Secure Connections (`SC_Host` / `SC_Controller`)：

1. 在手机「开发者选项」开启 **启用蓝牙 HCI 信息收集日志**，重启蓝牙并完成一次配对；
2. 执行 `adb bugreport bugreport.zip`；
3. 用自带零依赖 Python 脚本解析：

```bash
python tools/parse_btsnoop.py bugreport.zip 58:18:62
```

---

## 注意事项

- 当手机 `LeAudioService` 的 `isDualModeAudioEnabled = false` 时，开启 LE Audio 会自动关闭系统蓝牙详情页中的「媒体音频（A2DP）」和「通话音频（HFP）」开关（音频仍通过 LC3 正常播放和通话）。**若手动把这两个开关重新打开，系统会切回 LDAC**，再次执行 `to-lea` 即可恢复。
- 策略修改会持久化写入系统蓝牙数据库，日常断连重连无需重复执行。
- 本项目不修改系统分区、不绕过内核安全边界，所有操作均基于 Android 标准蓝牙 Binder API。

## License

MIT
