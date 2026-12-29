# Qz-UILib Platform

把 [Core](https://github.com/QuanhuZeYu/Qz-UILib-Core) 声明的页面画到窗口里。这里提供独立桌面宿主，以及字体、OpenGL、LWJGL 和媒体适配器。**游戏玩家直接下载 [Minecraft 完整包](https://github.com/QuanhuZeYu/Qz-UILib#安装)**，不必逐个安装这些模块。

## 运行桌面示例

使用 Java 21 和支持 OpenGL 的桌面环境。在仓库根目录准备 [Core 依赖](gradle.properties) 后，运行 `desktopGallery` 打开组件广场。已有上游 Maven 仓库可跳过第一条命令；否则用第一条命令输出的 `QZ_BASELINE_REPOSITORY` 替换 `<URI>`。

```text
node tools/uilib-baseline.mjs --repository build/ci/baseline
./gradlew desktopGallery -PuilibRepository=<URI>
```

- 只看设置页：将任务名换成 `runDesktopSettings`。
- 打包独立应用：运行 `desktopDist`，解压 `build/distributions/` 下的 ZIP，用 `bin/qz-desktop.bat` 或 `bin/qz-desktop.sh` 启动。默认打开设置页。
- 接入自己的页面：参考 [DesktopApplication](src/desktop/java/club/heiqi/uilib/host/desktop/DesktopApplication.java) 的窗口循环，用 [DesktopWindow](src/desktop/java/club/heiqi/uilib/host/desktop/DesktopWindow.java) 的 `open(Path, ScenePage)` 传入页面。

## 选择依赖

| 需求 | 模块 |
| --- | --- |
| 独立 Java 21 窗口 | `desktop` |
| 在已有宿主中绘制文字与界面 | `font-adapter`、`gl-renderer`，按宿主选择 `lwjgl2-adapter` 或 `lwjgl3-adapter` |
| 音视频播放 | `media-adapter` |

从 Maven Central 使用桌面宿主时，请选 `5.0.0-beta5`。`5.0.0-beta8` 使用下面的 GitHub Maven ZIP。

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("asia.quanhuzeyu.uilib:desktop:5.0.0-beta5")
}
```

使用 GitHub 发行版时，将 [Platform 5.0.0-beta8](https://github.com/QuanhuZeYu/Qz-UILib-Platform/releases/download/5.0.0-beta8/qz-uilib-platform-5.0.0-beta8-maven.zip) 和 [Core 5.0.0-beta7](https://github.com/QuanhuZeYu/Qz-UILib-Core/releases/download/5.0.0-beta7/qz-uilib-core-5.0.0-beta7-maven.zip) 解压到同一本地 Maven 仓库。将示例中的 `mavenCentral()` 改为 `maven { url = uri("本地仓库目录") }`，桌面宿主版本改为 `5.0.0-beta8`。

Java 8 项目选用适配器的 `java8` 分类，关闭传递依赖，并显式引入 `asia.quanhuzeyu.uilib:core:5.0.0-beta7:java8`。

## 构建与验证

沿用上面的 `-PuilibRepository=<URI>`。`build` 完成构建，`desktopDeviceVerify -PdeviceCheck=host` 在真实窗口中检查字形、输入和配置重载。`publishWorkspace` 将本仓制品写入指定的本地 Maven 仓库。

[5.0.0-beta8 更新说明](.changelogs/5.0.0-beta8.md) · [桌面规格](specs/host/2026-10-11-uilib-desktop-spec.md) · [桌面任务](gradle/desktop.gradle) · [原生依赖](gradle/native-runtime.gradle) · [构建](build.gradle)

[发行记录](https://github.com/QuanhuZeYu/Qz-UILib-Platform/releases) · [MIT](LICENSE) · [第三方许可](THIRD-PARTY-NOTICES.md)
