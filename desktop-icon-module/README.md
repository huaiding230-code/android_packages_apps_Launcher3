# Trebuchet 图标与名称模块

这是一个独立的 LSPosed Modern API 模块，只修改系统 Trebuchet 的应用图标和显示名称。

## 设计边界

- 作用域仅为 `com.android.launcher3`。
- 不提供独立桌面，不注册 HOME，不替换 Trebuchet。
- 不修改最近任务、手势、Taskbar、小组件、壁纸、主题和桌面布局。
- 不修改系统 APK、framework 或 PackageManager 的全局返回值。
- 禁用模块并重启 Trebuchet 后，原始图标和名称恢复。

## 使用

1. 安装模块，在 LSPosed 中启用并将系统 Trebuchet（`com.android.launcher3`）加入作用域。
2. 重启 Trebuchet 进程，使 Hook 生效。
3. 在系统桌面长按应用图标，点菜单里的“编辑”。
4. 修改名称、选择图标，点“确认”。“恢复默认”会清除该应用保存的名称和图标覆盖。

编辑器以紧凑浮动窗口显示。选择图标后会复制成 PNG 并存入 LSPosed Remote Files；不会移动或删除原图片。保存完成后，即使删除原图片，已设置的图标仍会保留。替换旧图标时模块会清理旧副本。

## 实现

- Xposed API：Modern API 102。
- 配置：LSPosed Remote Preferences。
- 图片：LSPosed Remote Files，按 Android 用户和 Activity 组件分别保存。
- 图标覆盖点：`IconLoadRequest.getIcon()`，让 Trebuchet 的正常图标工厂处理自定义图标。
- 自定义 PNG 有透明通道时直接使用其 alpha 生成单色图层；不透明图片使用 Launcher3 的单色生成算法。
- 名称覆盖点：`IconCache.applyCacheEntry()`。
- 刷新入口：`LauncherModel.onPackageIconsUpdated()`，复用系统桌面原有模型刷新机制。
- Hook 使用 Protective 异常模式；单个覆盖失败时继续原方法结果。

## 构建

需要 JDK 21、Android SDK 37 和 Gradle 9.5.1：

```sh
cd desktop-icon-module
gradle :app:assembleDebug
```

APK：`app/build/outputs/apk/debug/app-debug.apk`。
