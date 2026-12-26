# Isaac Sim 实时仿真部署说明

适用于现有 Windows 工作区和已配置 Isaac Sim 的独立 GPU 实例。材料包供离线展示，未附带 NVIDIA 运行环境、模型、SSH 密钥或 APK。

## 先做离线检查

从竞赛目录执行。使用 JDK 17、已配置的 Android SDK、Python 3.11 和项目已有的 Paramiko 环境。确认 adb 在本机可用。

~~~powershell
Push-Location 项目分支/android
.\gradlew.bat :mobile:testDebugUnitTest :mobile:assembleDebug
Pop-Location
Test-Path 项目分支/android/mobile/build/outputs/apk/debug/mobile-debug.apk
Test-Path isaac-franka-control/build/plan06/ka-franka.tar.gz
.\isaac-franka-control\Start-Plan10.cmd --test-only
~~~

两个路径均应存在，13 项故障注入应通过。启动器优先使用同级项目文件下已有的 Python 解释器，否则调用 PATH 中的 python。缺基础包时先恢复经过校验的计划 6 构建产物。历史复现实例采用 Isaac Sim 6.0.0.1 与 RTX 4090。空白 CUDA 实例需另行准备许可、驱动、运行时及 Franka 资产，按仿真仓库 docs/environment-snapshot.txt 与 asset-hashes.txt 核对版本。

## 联机顺序

1. 仅在已授权且 GPU 已启动的情况下运行。退出占用 18763 或 18764 的旧预览，启动 Android Studio Pixel_6a。真机操作列入附加计划 2。
2. 双击 isaac-franka-control/Start-Plan10.cmd，不加参数。选对设备，输入 I 更新分支调试包。核对云平台当前 SSH 地址、端口和受信主机指纹，通过交互输入凭据。不要将凭据写进材料或日志。
3. 启动器在专项测试通过后运行 simulation/stream.py --apk --metrics。它以计划 6 包为基础生成 build/plan09 包，按内容摘要部署至独立目录。查看 runs/plan09 的运行记录。首次加载可能需数分钟。以新帧持续更新为就绪依据。
4. 进入动作实验室，启用联机预览。校准并开始录制，小角度慢转，松开检查保持，再接管。确认目标后反向归零并标记，保存并导出。分别检查两种回放。模拟器可验证交互，传感器手感待真机。
5. 退出前松手，核对 STOP 与停止读回，关闭联机预览并在终端按 Ctrl+C。检查远端常驻进程状态。实例计费与脚本退出独立，电源操作由实例负责人决定。

## 问题定位

| 现象 | 先检查 |
|---|---|
| 认证失败 | 对照当前实例端口、SSH 登录方式及主机指纹，禁止跳过校验 |
| 能连但无画面 | 用 adb -s 设备序列号 reverse --list 检查双端口，区分模型未就绪、旧历史回放和断帧 |
| 桌面网页空白 | 当前 APK 模式以应用内新帧为准。历史桌面路径可用 Start-Plan6.cmd 选择 2 单独检查，退出后再联机 |
| 控制超时 | 保存网络记录，检查 RTT 与采样间隙，保持 200 ms 保护 |
| 停止未确认 | 暂停接管，核对远端冻结和读回。故障锁定后排查并重启仿真，再校准 |
