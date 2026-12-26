# 实时链路入口

实时控制跨两个独立仓库维护。此目录提供接口导航，避免复制正在维护的服务代码。

- 手机端见 [LivePreview](../android/mobile/src/main/java/lab/motion/LivePreview.java)、[PreviewHttp](../android/mobile/src/main/java/lab/motion/PreviewHttp.java)、[SimView](../android/mobile/src/main/java/lab/motion/SimView.java)。
- 联机入口在同级 isaac-franka-control/Start-Plan10.cmd。仿真仓库 simulation 下的 stream.py 与 phone.py 负责电脑桥接，live.py、clutch.py 与 drive.py 实施会话、离合和仿真约束，video.py 生成画面。
- [协议](../docs/实时通信协议设计.md) · [部署](../docs/IsaacSim实时仿真部署说明.md) · [移植](../docs/总项目移植与接口说明.md) · [答辩资料](../docs/计划12交付索引.md)
