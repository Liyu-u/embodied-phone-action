# 知行合一 · 手机姿态示教开发指南

**Knowledge Action（KA）｜赛题二「AI融入日常」｜embodied-phone-action**

知行合一是一款基于多模态交互的桌面具身智能助手。这个仓库负责 Android 手机如何采集、表达、传输和复用一段动作。首个交付是让另一位同学拿到一份真机轨迹，不连接手机也能在 Isaac Sim 复现夹爪转动，并解释误差来自哪里。

[快速开始](#start) · [接口](#api) · [实验与验收](#test) · [反馈流程](#update) · [反馈模板](docs/反馈模板.md) · [参考资料](#refs)

## 当前交付版

[第五轮算法与实验结果](docs/第五轮整改-精细姿态与实验可信度交接.md) · [录制及 STOP 规范](docs/第四轮整改-会话完整性与停止确认交接.md) · [组员接入](docs/陀螺仪交接与操作.md) · [移植方案](docs/总项目移植与接口说明.md)

使用 JDK 17、Android SDK 36、Python 3.11。可在仓库根目录运行以下命令。合成样例无需 GPU、手机或原始录制。调试 APK 位于 android/mobile/build/outputs/apk/debug/。历史实验章节保留当时数据，当前接口以第四、五轮文档为准。

~~~powershell
python -B -X utf8 analysis/handoff.py docs/示教交接样例.zip
python -B -m pytest -q tests
Push-Location android
.\gradlew.bat :mobile:testDebugUnitTest :mobile:assembleDebug "-Dorg.gradle.jvmargs=-Xmx2048m -Dfile.encoding=GBK"
Pop-Location
~~~

首次 Gradle 构建需可用的 SDK 与依赖。Python 单测需要 pytest。联机时将本仓库命名为“项目分支”，与 isaac-franka-control 同级，使用后者的 Start-Plan9.cmd。真机校验和按设备调整参数仍待执行。

## 1. 目标与范围

建议主场景为桌面收纳。用户说“把红盒放到中间，按我示范的方向摆”，在手机画面点选其中一个红盒，转动手机并按确认。助手展示目标预览，执行后重新观察盒体位置和标签朝向。若用户只是指定朝向，机器人自行规划如何到达，避免把人手复位也当成任务的一部分。

| 阶段 | 用户能做什么 | 放行证据 |
|---|---|---|
| P0 独立采集 | 竖握校准、录制、确认、回零、导出 | 一份实体手机原始记录、可解析轨迹和误差表 |
| P1 文件回放 | 无手机时让仿真 Franka 按时间顺序定点转腕 | 三轴正负方向正确，工具中心偏移和实际角度有记录 |
| P2 实时跟随 | 按住跟随、松开停止，断连后保持停止 | 接收、执行、停止回执及异常测试通过 |
| P3 多模态任务 | 文字调用已保存朝向，点选对象，验证收纳结果 | 成功、歧义澄清、条件不符拒绝、纠错复核各一例 |
| P4 六自由度 | 手机向前移动时夹爪前移，倾斜时同步转动 | 独立测量位移、转角、耦合误差、失跟和重定位 |

首轮按主项目 v0.5 只做仿真、固定工具中心和逐轴 ±15°。后续场景可用办公印章归位、科研样件入槽、学习文具摆放、厨房空盒整理分别检验泛化。真机机械臂接入另行评审。

**当前状态**　独立 Android 工程支持 P0 采集、确认、归零和 ZIP 导出。预览与新录制先经过 One Euro 防抖，再按开关选择智能轴吸附。会话包保留原始、防抖和最终输出三套相对姿态。详见 [One Euro 防抖对照实验](docs/OneEuro防抖实验与集成.md) 和 [智能轴吸附与快速多轴测试](docs/智能轴吸附实验与集成.md)。P1 已在 Isaac Sim 中完成文件回放和确认目标实验，见 [服务器接入与功能分析](docs/IsaacSim服务器接入与功能分析.md)。独立仿真链路已完成模拟器联调。工具映射和真机端到端表现仍待验收。参见[示教交接与操作](docs/陀螺仪交接与操作.md)。

<a id="start"></a>
## 2. 第一次上手

主项目为 [Liyu-u/Knowledge_Action](https://github.com/Liyu-u/Knowledge_Action)。已有副本可直接使用。以下示例在 Windows PowerShell 执行，按实际位置调整目录。先验证接收器，无需手机、GPU 或云端账号。

~~~powershell
Set-Location D:\Knowledge_Action
py -m venv .venv-motion
.\.venv-motion\Scripts\python.exe -m pip install pytest
.\.venv-motion\Scripts\python.exe -m pytest -q test_motion.py
.\.venv-motion\Scripts\python.exe motion.py
~~~

保持第一个终端运行，在第二个终端发送合成数据。只对本机无仿真的接收器执行。

~~~powershell
Set-Location D:\Knowledge_Action
@"
import socket, time
with socket.create_connection(('127.0.0.1', 8765), timeout=2) as s:
    assert s.recv(1) == b'M'
    for frame in ('[1,0,0,0]', '[0.99144486,0.13052619,0,0]', 'stop'):
        s.sendall((frame + chr(10)).encode())
        time.sleep(0.12)
"@ | .\.venv-motion\Scripts\python.exe -
~~~

预期依次看到单位姿态、约 +15° 的 X 轴四元数、STOP。连接被拒绝时检查接收器和端口。收到 M 只表明建立了旧协议连接。结束时在接收端按 Ctrl+C。主项目 test_motion.py 在本次检查时通过 6 项，仅覆盖既有代码。

### Android 基线

1. 用 Android Studio 打开主项目根目录，按 PHONE.md 配置 Android SDK、Gradle 和项目依赖。使用已授权的实体设备，执行 adb devices 检查状态。构建命令为 .\gradlew.bat :mobile:assembleDebug，安装命令为 adb install -r mobile\build\outputs\apk\debug\mobile-debug.apk。多台设备用 adb -s 指定序列号。
2. 在动作实验室竖握手机，屏幕面向自己，锁定屏幕方向。记录机型、系统、传感器类型和握持方向。选“以当前姿态校准”，静止检查接近单位四元数。
3. 开始录制时保持起始姿态，现有代码会重新设置基准。用刻度夹具转动约 +15°，保持一秒，回零，保存录制，点击“回放上次动作”。检查显示变化。此操作只验证本地预览。
4. 当前独立动作实验室在 Main.java 中提供确认、归零、事件化采集和导出，录制最长 60 秒。本地回放与 ZIP 采用同一批传感器样本。回放时间保存为相对毫秒，界面约每 40 ms 刷新，ZIP 保留纳秒时间戳。

## 3. 开发顺序和交接

| 建议时间 | 负责方与任务 | 完成后交给谁 |
|---|---|---|
| D1–2 | ③手机端建立采集、导出和样例。①仿真端固定初始关节、工具中心与场景版本 | 双方交换单位姿态与三个轴正负样例 |
| D3–4 | ③用夹具做基线。①绕过手机，单独驱动仿真。②确认任务字段，④准备候选物体图 | 冻结坐标表、基线和验收容差 |
| D5–6 | ③实现文件校验和按时间回放。①记录实际工具位姿及拒绝原因 | 同一轨迹对齐输入、目标和观测 |
| D7–8 | ①③接实时通道、独立停止机制。②保证自动任务与人工控制互斥 | 断连、乱序、停止和重连测试报告 |
| D9–10 | ②接技能保存与条件检查。④提供点选对象。四方回归 | 演示定点旋转、保存、回放、拒绝及回归清单 |

这是首轮建议排期。收纳整任务和六自由度独立排期。若实时传输未达标，演示文件回放并明确标注。建议新增 android/、receiver/、replay/、fixtures/、tests/、reports/。主项目只保留一个正式 Android 入口，独立仓库按接口提交可移植代码，迁移时记录双方提交号。

<a id="api"></a>
## 4. 接口与算法

### 4.1 新轨迹格式草案 v1

每个会话单独保存 meta.json、frames.jsonl、feedback.jsonl 和 result.json。元数据包含版本、设备、实际传感器类型、坐标定义、标定值、场景、起始位姿及容差版本。以下为合成片段，角度由四元数表达。

~~~jsonl
{"v":1,"session":"demo01","seq":0,"t_ns":0,"event":"calibrate","frame":"phone_calibrated","q_wxyz":[1,0,0,0],"enabled":false}
{"v":1,"session":"demo01","seq":1,"t_ns":1000000000,"event":"sample","frame":"phone_calibrated","q_wxyz":[0.99144486,0.13052619,0,0],"enabled":true}
{"v":1,"session":"demo01","seq":2,"t_ns":1100000000,"event":"confirm","frame":"phone_calibrated","q_wxyz":[0.99144486,0.13052619,0,0],"enabled":true}
{"v":1,"session":"demo01","seq":3,"t_ns":2000000000,"event":"sample","frame":"phone_calibrated","q_wxyz":[1,0,0,0],"enabled":true}
{"v":1,"session":"demo01","seq":4,"t_ns":2100000000,"event":"stop","enabled":false}
~~~

- seq 在会话内递增。t_ns 为相对校准时刻的单调纳秒数。另存原始 SensorEvent.timestamp、原始姿态与采样质量。示例为稀疏展示，禁止直接用于实时保活。
- calibrate 只设置基准，sample 是采集记录。旧 enabled 字段不能证明已授权，新增状态说明见[交接文档](docs/陀螺仪交接与操作.md)。confirm 保存确认帧和目标，不能被后续回零覆盖。stop 不依赖姿态解析，优先停止。失效会话不可继续发送运动指令。
- 反馈按 session、seq 关联，包含接收时间、执行时间、实际位置（米）、实际姿态、状态及原因。区分 received、applied、verified、rejected、stopped。每次回放创建新 run_id，保留原始示教编号。
- 文件回放按相邻时间差调度，缺失或过长间隔应暂停并报告。实时流只处理最新有效帧，禁止恢复连接后追赶积压动作。

### 4.2 坐标转换

采用右手系、主动旋转和 [w,x,y,z]。竖屏手机 X 向右，Y 向顶部，Z 垂直屏幕朝外。工具坐标由①提供轴向图，双方签认映射矩阵 B。不能凭画面左右直接猜符号。

1. 检查四个有限数值和范数，归一化，必要时将相邻点积为负的四元数取反以保持连续。
2. 计算 q_rel = inverse(q_start) ⊗ q_now。每帧均相对起始姿态，不能逐帧叠加相同角度。
3. 令 B 将手机坐标转换到工具坐标。目标旋转 R_goal = R_tool_start · B · R_rel · Bᵀ，位置固定为初始工具中心。先用合成数据核对矩阵方向，再上实体手机。
4. 同一条录制有两种用途。完整回放应回到起点，调用已保存目标应停在确认角度。分别编写断言。
5. 物体姿态需考虑夹爪与物体间的抓取变换。放置后由新观测核验物体朝向。标签不可见时返回未验证，禁止用夹爪角度替代。

### 4.3 兼容旧链路与停止

主项目 motion.py 只接受工具系四元数数组或 stop，按行发送，不能直接喂入 JSONL 对象。适配器先验证会话、时效、坐标并完成映射，再输出旧格式。旧解码器将旋转裁至 45°，必须在裁剪前记录原值并拒绝越界请求。旧代码约 220 ms 后不再返回旧姿态，连接读取超时为 400 ms。这些值仅描述原型。停止下发新目标不等于机械臂已经停住。

控制器须独立监测超时、松手、切后台、断连、失跟、不可达与碰撞风险。触发后撤销控制权、清除队列、调用仿真停止或保持接口，观测运动停止后回执。禁止自动恢复，重新配对或确认有效会话、校准并使能后才能继续。实时通道需扩展现有授权网关，禁止把本地测试端口直接暴露到公网。
<a id="test"></a>
## 5. 研究方法与验收

先用基线确定角度、位置、延迟和停止时间的容差，由①③共同记录数值及理由，再用新数据验收。不得看完验收结果后追改阈值。没有独立参考时只报告重复性。

| 研究问题 | 实验设计 | 必报指标 |
|---|---|---|
| 手机测量是否可靠 | 刻度夹具固定轴，X/Y/Z 各 ±15°，每方向 5 次，每次回零。另静止 60 秒 | 30 次独立结果、方向错误、角度偏差、回零误差、漂移、采样间隔 |
| 偏差来自哪一段 | 合成轨迹驱动仿真，再用真机文件，最后实时流。固定起点、映射、仿真步长 | 参照对手机、映射目标对实际工具的分段误差，最大位置偏移 |
| 滤波是否改善体验 | 同一原始序列分别不滤波和使用候选滤波器，参数只在基线调节 | 静止抖动、峰值衰减、动作延迟，保留变差结果 |
| 停止是否可靠 | 分别注入松手、断连、过期、乱序、非法值、越界、不可达、后台及任务抢占 | 触发到实际停止耗时、停止后位移、是否收到旧指令，逐项通过 |
| 多模态是否有帮助 | 建议先邀 5 位用户轮换纯文字与多模态，完成同色物体选择、指定方向、重复摆放 | 耗时、澄清次数、人工接管、首次成功、纠正后成功；小样本仅作探索 |
| 经验能否复用 | 同一批新布局分别启用和禁用经验，加入抓取方向改变的反例 | 命中、拒绝、误用、最终任务成功，各给分母 |

**计算口径**

- 角度误差为 2 × acos(clamp(abs(dot(q1,q2)),0,1)) × 180/π，输入先归一化。另报逐轴有符号角度检查反向。工具中心偏移取每帧与初始位置欧氏距离的最大值，换算毫米。
- 在手机同一单调时钟上计算采样至收到执行回执的时间，报中位数、P95、样本数和丢失数。禁止直接相减未同步的手机和服务器时间。另用同画面录像核对可见延迟。
- 独立任务为分母，按成功、失败、阻断、停止、未验证分类。纠正成功仍保留首次失败。一条任务中的五个动作不算五次任务。
- 每轮保留配置、版本、原始输入、接收日志、实际轨迹、失败样本和复现命令。停止机制任一用例失效，暂停实时演示，修复后全量复测。
- 合入主项目前回归原有 24 条离线用例、文字搬运、策略摘要一致、应用重启只查回执不重复执行。记录测试环境和未跑项。

## 6. 接入 ABCD 与扩展路线

A 将自然语言、照片候选、触控对象及示教编号合并。物体不唯一时点选，方向冲突时展示预览请求确认。B 按场景、物体、抓取关系、目标坐标和技能版本检查复用条件。条件改变时重新规划。C 获取唯一控制权，执行后返回实际轨迹。D 用释放后的新观测验证位置、方向和稳定性。只有验证通过的记录可进入复用库。

若仅朝向错误且重新抓取可行，建议限定一次纠正并重新核验。安全停止、观测缺失或条件不明时退出并报告，禁止绕过已有停止规则。

六自由度扩展先核验手机兼容性。在同一输入接口增加 position_m、tracking_state、origin_id。标定摄像头到握持中心偏移，用校准时固定的坐标映射转换相对位移。测试直线 10 cm、原地转动、边移边转、松开离合后重新抓握、遮挡失跟。跟踪原点变化后重新标定。保留纯姿态模式，不用加速度二次积分替代空间定位。

<a id="update"></a>
## 7. 反馈、更新与合并要求

1. **开工前**用 [反馈模板](docs/反馈模板.md) 记录任务编号、负责人、依赖、验收条件和基线。每个分支只解决一个可验收问题。
2. **每个开发日结束**更新已完成、证据、未完成、阻塞和下一步。未测写明原因。发现坐标反向、停止失效、重复执行或数据泄露风险时立即停止相关联调并通知接口双方。
3. **每轮实验后**新增 reports/<日期>/<run_id>.md，原始证据按 run_id 归档。修复后新开运行编号关联原失败。不得覆盖失败数据。大文件放团队批准的存储位置，仓库只留脱敏索引和校验值。
4. **提交合并前**在 PR 写明改动原因、复现命令、测试结果、未验证范围、回退方式。协议变更同步更新样例与测试，破坏兼容时提升版本并提供迁移说明。③与①共同核对坐标和停止行为，涉及技能字段请②确认。
5. **每周及里程碑**汇总指标与上轮差异、失败原因、风险和下一步。发布时记录本仓库与主项目提交号、依赖版本和变更日志。禁止提交配对码、令牌、私钥、个人照片和未经同意的录屏。

<a id="refs"></a>
## 8. 参考文献与方案选择

| 来源 | 重点阅读与迁移决策 |
|---|---|
| [主项目里程碑](https://github.com/Liyu-u/Knowledge_Action/blob/main/MILESTONE.md) · [团队公告](https://github.com/Liyu-u/Knowledge_Action/blob/main/ANNOUNCEMENT.md) | 复用四模块分工与先文件后实时的验收顺序。旧教学场景不作为当前产品定位 |
| [Android 位置传感器](https://developer.android.com/develop/sensors-and-location/sensors/sensors_position) · [SensorManager](https://developer.android.com/reference/android/hardware/SensorManager) | 对照旋转向量、航向漂移和 getQuaternionFromVector。首选原生方案，复用现有 Java 入口 |
| [LeRobot Phone](https://huggingface.co/docs/lerobot/v0.7.0/en/phone_teleop) · [动作转换源码](https://github.com/huggingface/lerobot/blob/main/src/lerobot/teleoperators/phone/phone_processor.py) | 参考校准、使能、动作字段和录制回放。SO 系列示例需替换运动学和控制接口 |
| [SpesRobotics teleop](https://github.com/SpesRobotics/teleop) · [ARCore 原理](https://developers.google.com/ar/develop/fundamentals) | WebXR 用于快速验证兼容机型，原生 ARCore 适合与现有应用整合。按失跟率和延迟比较 |
| [ARPose](https://github.com/cake-lab/ARPose) · [ArTeleop](https://github.com/Kassra-sinaei/ArTeleop) | 比较 Android 与 ROS 2 数据传输方案。首轮无须引入 ROS 2 |
| Chi 等，2024，[Universal Manipulation Interface](https://arxiv.org/abs/2402.10329) | 参考手持示教的相对轨迹表示与延迟处理，不能直接套用其硬件精度和实验结果 |
| [TeleMoMa](https://openreview.net/forum?id=TLqnVvBGxh) | 参考多输入设备与执行器之间的模块边界，保留替换手机输入源的能力 |

引用代码前记录链接、提交号、许可证和改动范围。区分论文报告、上游示例与本项目实测。不要将上游功能写成已完成成果。
