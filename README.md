# Qz-UILib Platform

为 [Core](https://github.com/QuanhuZeYu/Qz-UILib-Core) 提供字体、GL、LWJGL、媒体与独立桌面宿主。游戏用户请下载 [Minecraft 完整安装包](https://github.com/QuanhuZeYu/Qz-UILib#安装)。

## 开发接入

```kotlin
repositories { mavenCentral() }
dependencies {
    implementation("asia.quanhuzeyu.uilib:font-adapter:5.0.0-beta5")
    implementation("asia.quanhuzeyu.uilib:gl-renderer:5.0.0-beta5")
}
```

按宿主选用 `lwjgl2-adapter` 或 `lwjgl3-adapter`，媒体功能使用 `media-adapter`，桌面宿主使用 `desktop`；均使用同一 group 与版本。

默认产物需要 Java 21。Java 8 接入须选用 `java8` classifier、关闭其传递依赖，并显式添加该 Platform 版本声明的 `core:java8`；`desktop` 仅支持 Java 21。

## 从源码构建

开发分支锁定的上游版本见 [gradle.properties](gradle.properties)。已有对应 Maven 目录时直接传 `-PuilibRepository=<URI>`；独立检出时按锁定提交准备依赖，再将下方 `<URI>` 换成输出的 `QZ_BASELINE_REPOSITORY`：

```text
node tools/uilib-baseline.mjs --repository build/ci/baseline
./gradlew build -PuilibRepository=<URI>
```

`versionInfo` 显示本仓 Git 版本与实际 Core 依赖。`publishWorkspace` 写入本地 Maven 目录，`desktopDist` 生成桌面分发包。正式发布前用 `verifyReleaseVersion` 核对工作区和精确的数字 annotated 标签。

桌面验收需要可见窗口：`./gradlew desktopDeviceVerify -PdeviceCheck=host -PuilibRepository=<URI>`。它会打开并关闭测试窗口，检查真实字形像素、输入、配置重载和重新开窗后的首击；结果见 `build/reports/host-desktop/`。

- [模块与 Java 目标](build.gradle) · [原生依赖](gradle/native-runtime.gradle) · [桌面装配](gradle/desktop.gradle)
- [桌面规格](specs/host/2026-10-11-uilib-desktop-spec.md) · [验证场景](gradle/verification.gradle) · [Maven 与发布资产](gradle/publishing.gradle)

[发行记录](https://github.com/QuanhuZeYu/Qz-UILib-Platform/releases) · [MIT](LICENSE) · [第三方许可](THIRD-PARTY-NOTICES.md)
