# Qz-UILib Platform

UILib 的字体、GL、LWJGL、媒体与桌面适配。游戏用户请使用 [Minecraft 发行包](https://github.com/QuanhuZeYu/Qz-UILib/releases/tag/5.0.0-beta3)。

## 开发接入

```kotlin
repositories { mavenCentral() }
dependencies {
    implementation("asia.quanhuzeyu.uilib:font-adapter:5.0.0-beta3")
    implementation("asia.quanhuzeyu.uilib:gl-renderer:5.0.0-beta3")
}
```

按宿主选用 `lwjgl2-adapter` 或 `lwjgl3-adapter`，媒体功能使用 `media-adapter`，桌面宿主使用 `desktop`；均使用同一 group 与版本。

默认产物需要 Java 21。Java 8 接入须选用 `java8` classifier、关闭其传递依赖，并显式添加该 Platform 版本声明的 `core:java8`；`desktop` 仅支持 Java 21。

源码构建直接运行 `./gradlew build`，自身版本只取本仓 Git；正式发布由 `verifyReleaseVersion` 校验干净工作区上的数字 annotated 标签。Core 依赖独立选择：`-PuilibCoreVersion` 优先于 `-PuilibDependencyVersion`、兼容别名 `-PuilibVersion`，默认 `5.0.0-beta5`。`versionInfo` 同时显示自身版本与 Core 依赖；CI 按 `uilibCoreTag` 下载该依赖的 Maven ZIP。`-PuilibRepository` 与 `publishWorkspace` 继续使用显式本地 Maven 目录。

[下载与更新说明](https://github.com/QuanhuZeYu/Qz-UILib-Platform/releases/tag/5.0.0-beta3) · [桌面接入](specs/host/2026-10-11-uilib-desktop-spec.md)

[MIT](LICENSE) · [第三方许可](THIRD-PARTY-NOTICES.md)
