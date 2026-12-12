# viphook

一个约 35 KB 的 Xposed 模块：让**番茄小说**与**红果短剧**在本地表现为「已开通 VIP、全场景无广告、付费内容可读」（红果另含**直播整体屏蔽**），并给**酷安**做广告净化与界面精简、给**菜鸟**做开屏与信息流广告屏蔽。它不修改、不重打包、不重签名目标 App，只在运行时改写 App 自己的判断方法或数据列表。

| 项 | 值 |
|---|---|
| 包名 | `com.vip.hook`（模块自身） |
| 作用目标 | `com.dragon.read`（番茄小说）、`com.phoenix.read`（红果短剧）、`com.coolapk.market`（酷安）、`com.cainiao.wireless`（菜鸟） |
| 产物 | `viphook.apk`（见「构建」一节的 md5 校验） |
| 运行环境 | 已 Root + LSPosed / EdXposed，Xposed API ≥ 54 |

## 项目做什么

目标 App 的会员态与广告开关并不是散落在各处的判断，而是集中在 `PrivilegeManager` 这一个类里：界面问它「是不是 VIP」「这个场景有没有免广告权益」「章节末要不要显示开通入口」，它回答是或否。

本项目做的就是**改写这一层的回答**：凡是「有没有权益」的询问都答「有」，凡是「要不要展示付费引导」的询问都答「不要」。App 自己的业务代码、UI、播放逻辑一行都不用改，它们照常按「用户是 VIP」的分支走。

因此它只改变客户端的判断结果，**不改变服务端**：VIP 专享内容的下发、播放鉴权、CDN 签名仍按真实账号权益执行。

### 与原版 App 的行为对比

| 场景 | 原版 App | 模块生效后 |
|---|---|---|
| 会员身份（`isVip` / `isAnyVip`） | 读取登录账号的会员状态与下发结果 | 恒为「是」 |
| 广告判断（`hasNoAdPrivilege` 等各场景开关） | 按账号权益逐项判断，无权益则拉广告 | 各场景一律「有免广告权益」 |
| 按 key 查询权益（`hasPrivilege` / `isNoAd`） | 查本地权益表，未命中返回 false | 不论 key 一律 true |
| 书籍广告状态（`isBookAdFree`） | 返回状态码，0 表示有广告 | 恒返回 `1` |
| 章节末开通入口（`showPayVipEntranceInChapterEnd`） | 非会员时展示付费引导 | 不展示 |
| 付费书 / 会员短剧 / 短篇 | 无权益时提示购买或试读 | 按有权益放行 |
| 评论限制（`checkCommentForbidden`） | 按账号状态限制 | 不限制 |
| 服务端下发的 VIP 内容 | 按真实账号权益 | **不变**（这是模块的边界） |

## 代码构成

```
fanqie/
├── viphook.apk                  # 构建产物（可直接安装）
├── build.sh                     # 一键构建
├── AndroidManifest.xml          # 模块声明
├── assets/xposed_init           # 模块入口类名
└── src/
    ├── main/java/com/vip/hook/HookMain.java        # 全部 hook 逻辑
    └── stubs/java/de/robv/android/xposed/          # 编译期 API 占位
        ├── IXposedHookLoadPackage.java
        ├── XposedHelpers.java
        ├── XposedBridge.java
        ├── XC_MethodHook.java
        ├── XC_MethodReplacement.java
        └── callbacks/XC_LoadPackage.java
```

各部分职责：

- **`AndroidManifest.xml`** — 声明自己是一个 Xposed 模块：`xposedmodule=true`、`xposedminversion=54`、模块名与描述。没有 Activity、没有权限、没有资源。
- **`assets/xposed_init`** — 一行文本 `com.vip.hook.HookMain`，框架加载模块时读的就是它。
- **`HookMain.java`** — 全项目唯一的业务代码，约 170 行。实现 `IXposedHookLoadPackage`，在目标 App 进程启动时被调用一次。
- **`src/stubs/`** — Xposed API 的**空壳**，只为让 `javac` 编译通过。它们不会进 dex（`build.sh` 喂给 `d8` 的只有 `com/vip/hook/*.class`），运行期由 LSPosed 提供真实实现。
- **`build.sh`** — `javac` → `d8` → `aapt2 link` → `zipalign` → `apksigner` 五步出包。

### `HookMain` 的内部结构

代码分四层，由外到内：

| 方法 | 职责 |
|---|---|
| `handleLoadPackage` | 唯一入口：判定目标 → 解析类 → 注册 hook → 写日志 |
| `isTarget` | 包名白名单，只放行 `com.dragon.read` 与 `com.phoenix.read` |
| `findFirstClass` | 按候选数组依次 `XposedHelpers.findClass`，返回第一个命中的类 |
| `hookPrivilege` | 逐个注册 16 个 `PrivilegeManager` 上的 hook |
| `hook` | 单条注册：拼参数数组 → `returnConstant` → `findAndHookMethod`，异常吞掉并返回是否成功 |

两个设计上的取舍：

1. **类路径探测而非写死**。两个 App 同源但包名不同，内部类可能叫 `com.dragon.read.*` 也可能叫 `com.phoenix.read.*`；先试前者、失败再试后者，命中即用，省掉两套重复的注册逻辑。
2. **逐条 try/catch**。某个方法在目标版本中改名或消失时，只失效这一条，不影响其余，也不会让宿主崩溃——代价是失败静默，所以加载完会写一行日志。

### 注册逻辑长什么样

```java
if (!isTarget(lpparam.packageName)) return;                  // 包名闸门
Class<?> pm = findFirstClass(cl, PRIVILEGE_CLASSES);         // 解析目标类
hook(pm, "isVip", Boolean.TRUE);                             // 无参方法
hook(pm, "isBookAdFree", Integer.valueOf(1), String.class);  // 带参方法
XposedBridge.log("[viphook] " + pkg + " 已加载，生效 hook 数=" + n);
```

`hook()` 的可变参数是**方法参数类型**，`returnConstant` 作为回调追加在末尾。返回值类型必须与方法原型严格一致——`isBookAdFree` 是 int，就返回 `Integer 1`，写成 `Boolean` 会静默失配。

## Hook 清单

### `PrivilegeManager`（16 条）

| # | 方法 | 参数 | 固定返回 | 作用 |
|---|---|---|---|---|
| 1 | `isVip` | — | `true` | 基础会员判断 |
| 2 | `isAnyVip` | — | `true` | 任一会员类型判断 |
| 3 | `isForeverNoAd` | — | `true` | 永久免广告标记 |
| 4 | `hasNoAdPrivilege` | — | `true` | 免广告权益 |
| 5 | `hasNoAdFollAllScene` | — | `true` | 全场景免广告 |
| 6 | `hasNoAdForShortSeries` | — | `true` | 短剧免广告 |
| 7 | `hasNoAdReadConsumptionPrivilege` | — | `true` | 阅读消耗场景免广告 |
| 8 | `hasPrivilege` | `String` | `true` | 通用权益查询一律放行 |
| 9 | `isNoAd` | `String` | `true` | 按场景 key 的免广告查询 |
| 10 | `isBookAdFree` | `String` | `Integer 1` | 书籍广告状态码（int，不是 boolean） |
| 11 | `showPayVipEntranceInChapterEnd` | — | `false` | 章节末付费入口不展示 |
| 12 | `adVipAvailable` | — | `true` | 广告型 VIP 可用性 |
| 13 | `hasReadPaidBookPrivilege` | — | `true` | 付费书可读 |
| 14 | `hasVipShortSeriesPrivilege` | — | `true` | 会员短剧权益 |
| 15 | `canReadShortStory` | — | `true` | 短篇可读 |
| 16 | `checkCommentForbidden` | — | `false` | 解除评论限制 |

### 混淆类（1 条）

| 类#方法 | 参数 | 返回 | 说明 |
|---|---|---|---|
| `iv5.a#a` | `String` | `true` | 广告/权益判断。类名随版本混淆变化；在番茄 7.4.5.32 中 `a` 是字段而非方法，此条会静默失效，保留仅为兼容其他版本 |

## 构建

```bash
./build.sh                # 输出 viphook.apk
./build.sh /tmp/test.apk  # 指定输出路径
```

依赖：JDK、`/opt/android-sdk/build-tools/36.0.0`、`/opt/android-sdk/platforms/android-34/android.jar`。

流程：

1. `javac --release 11` 编译 `src/` 下全部 Java；
2. 把 stub 单独打成 `build/stubs.jar`，仅供 `d8` 解析符号；
3. `d8 --min-api 21 --lib build/stubs.jar` 只汇编 `com/vip/hook/*.class`，stub 不进 dex；
4. `aapt2 link` 生成二进制 manifest，`zip` 追加 `classes.dex` 与 `assets/xposed_init`；
5. `zipalign` 对齐，`apksigner` 签名。本机存在 `/root/keys/apk-sign.env` 时优先用统一发布密钥 `release.jks`；否则首次运行生成 `viphook.keystore`（口令 `viphook`）。换 key 后无法覆盖安装旧模块，需要先卸载。

校验产物：

```bash
md5sum viphook.apk                          # 52c89cf58c9a81a7638252e5acee6432（3.6）
unzip -p viphook.apk classes.dex | md5sum   # 342f8f37092f84ca011cf305e4a97907
unzip -l viphook.apk                        # manifest + resources.arsc + classes.dex + assets + 签名
```

> 本机 `apktool 2.9.3` 在 JDK 25 下会在 aapt2 阶段抛 `NullPointerException`，且其内置的 smali 汇编器没有 CLI 入口，因此项目不使用 apktool，改走 Java + `d8` 的构建链。

## 安装

1. 设备已 Root 并安装 LSPosed。
2. `adb install viphook.apk`。
3. LSPosed 中启用模块，作用域把**番茄小说、红果短剧、酷安、菜鸟都勾上**（模块自己按包名分流）。
4. 强制停止目标 App 再打开（模块在进程启动时加载，热重启无效）。
5. 看 LSPosed 日志，应出现：

```
[viphook] com.dragon.read 已加载，生效 hook 数=16
[viphook] com.cainiao.wireless 已加载，广告相关 hook 数=5
```

数字即成功挂上的条数。若为 0 或提示「未找到 PrivilegeManager」，说明该版本的类路径或方法签名变了。

## 适配新版本

类名、方法名、参数个数任一变化都会导致失配（静默）。排查思路：

```bash
BT=/opt/android-sdk/build-tools/36.0.0
$BT/aapt2 dump badging target.apk | head -1        # 确认包名
unzip -o -q target.apk 'classes*.dex' -d dex && cd dex
for f in classes*.dex; do
  strings -a "$f" | grep -q "privilege/PrivilegeManager" && echo "$f"
done
# 列出该类全部方法签名
$BT/dexdump classesN.dex | awk -v RS="Class #" \
  '/Class descriptor  : .L.*privilege\/PrivilegeManager;/' | grep -E "name|type"
```

拿到真实类路径后改 `HookMain.PRIVILEGE_CLASSES`，方法名有变则同步改 `hookPrivilege`；若是新包名，再往 `TARGET_PACKAGES` 里加一条。

## 2.0 新增

| 能力 | 目标 | 实现 |
|---|---|---|
| 移除底部「赚钱」tab | 番茄小说 | hook `com.dragon.read.pages.main.m5` 中入参为 `BookStoreAlignmentData` 的方法（`p`），在落库前从 `tabBarList` / `tabBarTypes` 里剔除 `BottomTabBarItemType.LuckyBenefit` |
| 移除底部「商城」tab | 红果短剧 | 同一套逻辑；红果的落库类是 `com.dragon.read.pages.main.b5`（同名 `m5` 只是 lambda），剔除 `ShopMall` |
| 直播屏蔽 | 红果短剧 | 页面 `LiveLiteActivity` 直接 finish；入口 `LiveLiteActivity$a.a/b` 置空；中枢 `NsLiveECImpl` 的 `handleSchema` / `handleRoomId` / `enterLiveRoom` / `interceptHandleLiveSchema` 在页面创建前断链；`LiveAdImpl` 不预拉流、点不动；7 个直播 Holder + 章末直播卡一创建就隐藏 |
| 酷安去广告 | 酷安 | 见下节 |
| 菜鸟去广告 | 菜鸟 | 见 [`菜鸟：开屏与信息流广告`](#菜鸟开屏与信息流广告) |
| 作用域预置 | 四个 App | `res/values/arrays.xml` 的 `xposedscope`：`com.dragon.read` / `com.phoenix.read` / `com.coolapk.market` / `com.cainiao.wireless` |

tab 的移除点选在配置落库那一层；但 `<clinit>` 里还写死了一份默认 tab 表（`m5.e` / `b5.e`），
服务端配置未下发时 `MainFragmentActivity` 读的就是这份，所以在 `q()` 之后还要清一次静态表。

构建时 `LOG_ENABLED=true ./build.sh` 可打开调试日志：除了 `XposedBridge.log`，还会用
`android.util.Log.e("viphook", …)` 输出到 logcat——LSPosed 2.x 不一定会把模块日志写进 logcat，
`adb logcat -s viphook` 是设备上最可靠的观察通道（需要 root 才能读全）。
默认 release 版 `LOG=false` 是编译期常量，不产生任何日志输出、也不写文件。

### 红果：直播屏蔽

红果 7.4.7.32 的直播是「App 侧薄壳 + 字节直播插件」：所有入口（信息流卡、章末卡、`sslocal://webcast_room`
schema、我的页入口）最后都收敛到 `LiveLiteActivity` 的两个静态启动方法。所以按下面四层一起断：

| 层 | 目标 | 动作 |
|---|---|---|
| 页面 | `com.dragon.read.component.biz.impl.live.ui.LiveLiteActivity` | `onCreate` / `onStart` / `onResume` 之后 `finish()`（兜底） |
| 入口 | `LiveLiteActivity$a` 的 `a(Context,long,Bundle)` / `b(Context,String)` | 置空 / 返回 false |
| 中枢 | `com.dragon.read.component.biz.impl.NsLiveECImpl` | `handleSchema`、`handleRoomId` 返回 false；`enterLiveRoom`、`interceptHandleLiveSchema` 吞掉 |
| 广告与卡片 | `com.dragon.read.ad.tomato.common.impl.LiveAdImpl`；`view.bookmall` 下的 `LiveRoomListHolder`、`LiveAvatarListHolder`、`BooksLiveHolder`、`EComLiveHolder(V2)`、`EComSearchLiveHolder`、`BookEcomLiveAreaCardHolder`；章末 `ChapterEndLiveCardItemView` | 不预拉流、点击不进场；holder 的 `itemView` 设 GONE 并压成 0 高 |
| 推荐流直播卡（兜底） | 卡片自带的宿主类不固定，实测 7.4.7.32 的「直播中 / 点击进入直播间」预览卡就不在上面几个 Holder 里 | 双保险：`TextView.setText` 命中「直播中」「点击进入直播间」即隐藏整条 item；同时盯 `View.onAttachedToWindow`，按 `id/iw2`、`id/jqu` 两个角标控件命中同一逻辑（覆盖布局里写死文案、不走 setText 的情况）。隐藏用 `TAG_ITEM_ROOT` 标记，列表复用前由 `bindViewHolder` 复位可见性与原始高度 |

隐藏类 hook 全部按「类名 + 方法名 + 参数个数」找方法再挂（`hookByName`），避免混淆参数类型导致
`findAndHookMethod` 解析失败。

### 酷安：加固下的做法

酷安 16.7.4 的 `classes.dex` 是**网易易盾加固**的壳：dex 头里只有 30 个 `com.netease.nis.wrapper.*` 类，
真实业务代码在运行时才解密，静态分析拿不到任何方法体。但壳里保留了原 dex 的字符串池，
**类名是全的**（约 3758 个 `com.coolapk.market.*`），所以依然可以按类名做精确 hook：

| 目标 | 实现 |
|---|---|
| 开屏广告（独立页） | 挂 `Activity.onCreate` before，类名匹配 `view.splash.` 前缀时给窗口加 `FLAG_NOT_TOUCHABLE` 并 `finish()`；只有它是任务根时才补拉 `MainActivity`，从后台返回时保留原页面 |
| 开屏广告（内嵌 Fragment） | 16.6+ 的开屏实际是 `SplashAdFragment`，挂在 `main_splash_ad` 容器里。只把容器设 `GONE` 会把 Fragment 留在「已添加」状态——画面没了，但开屏的滑动/摇一摇手势还活着，一滑就打开落地页。现在改为在 `onViewCreated` 之后用宿主自己的关闭通道 `setFragmentResult("SplashAd", {FINISH_REASON: "sdk_should_go_main"})` 结束开屏，宿主会正常移除 Fragment 并继续主界面；1.5 秒后 Fragment 仍在则直接 `remove()` 兜底 |
| 开屏 Activity 兜底 | 挂 `Activity.onResume`，广告页即使 onCreate 里的 `finish()` 没拦住窗口上屏，也会被再次结束并保持不可触摸 |
| 插屏广告 | 命中 `com.coolapk.market.view.ad.interstitial.InterstitialAdActivity`，只 `finish()`，保留它下面的页面 |
| 原生广告卡片（穿山甲 / TopOn） | 挂 `TextView.setText(CharSequence, BufferType)` 按角标文案兜底；同时给 `com.coolapk.market.view.ad.*` 下所有 View 的构造函数挂钩，容器一创建就隐藏所在列表 item |
| 推广卡片（「酷安专属优惠 / 去看看」） | 这类卡片没有任何「广告」字样，唯一稳定特征是按 `com.coolapk.market:id/action_view`（按资源 id 名匹配）出现的 CTA 文案，命中后隐藏所在 item |
| 列表 item 定位与留白 | `RecyclerView.Adapter#bindViewHolder`（final，所有子类必经）在绑定前给 item 根视图打 tag；隐藏时按 tag 命中，同时把高度压成 0（GridView / 部分列表只设 GONE 会留下整块空白），下次绑定前还原高度 |

信息流这块的坑，都是「时灵时不灵」的来源：

- 角标文案不一定是纯「广告」，还可能是「广告·京东」「推广」，早期版本的精确匹配会漏；
- 只挂单参 `setText` 会漏掉显式传 `BufferType` 的调用，现在挂两参（单参最终都走它）；
- 列表预取时 item 根视图还没挂到 RecyclerView 上，父链是断的，向上找 RecyclerView 会失败；
- 折叠只改 `visibility`，不改 `LayoutParams.height`：height 会跟着复用的 holder 流转，
  导致普通卡片变成空白行。

开屏这块的关键坑是「隐藏不等于结束」：16.7.x 的开屏由 `SplashAdFragment` + `splash_v9` /
`splash_view_coolapk` 组成，滑动/摇一摇跳落地页的手势挂在开屏自己的视图或宿主窗口上。
只对 `main_splash_ad` 调 `setVisibility(GONE)` 只是把画面藏了，Fragment 没有走宿主的
结束流程，手势监听还在，于是出现「看着是主界面，一滑却进了广告页」。正确做法是复用宿主
自己的 FragmentResult 关闭通道，让 MainActivity 按正常流程移除开屏。

还有一个更隐蔽的坑：**易盾壳会在 App 进程里塞一个阉割版 `XposedBridge`**（类名被改写成
`sA.kB.…  .XposedBridge`，只剩 `log`，没有 `hookMethod`）。直接调用
`XposedBridge.hookMethod(...)` 会抛 `NoSuchMethodError`，而且钩子是在安装阶段静默失败——
日志里只会看到 `No static method hookMethod(...)`。表现就是「开屏容器藏得住，Fragment 的
生命周期钩子却一个都没装上」。所以模块里所有动态钩子统一走
`hookMemberCompat(...)`（内部改用 `XposedHelpers.findAndHookMethod/Constructor`）。

另外，`ClassLoader.loadClass` 的钩子只能看到 `Class.forName` 这类调用；静态引用的类由 ART
直接从 dex 解析，根本不经过它，`SplashAdFragment` 就是这样漏掉的。现在在 Activity 起来后
用 `findClass(..., activity.getClassLoader())` 主动解析一次，把钩子补上。

运行时侦察仍然保留（`LOG_ENABLED=true` 构建）：挂 `ClassLoader.loadClass` 记录加载到的广告相关类，
用于后续把信息流广告也换成数据层过滤。

要彻底定位信息流广告的数据来源，需要在已 root 的设备上 dump 解密后的 dex（如 frida-dexdump）后再分析。

### 菜鸟：开屏与信息流广告

菜鸟 8.11.1207 没有加固壳，但是 R8 重打包过的（13 个 dex、7.8 万个类，全是 `aed`/`defpackage.*`
这种短名），又套了一层阿里自家的 `IpChange` 热修：**每个方法体里都有一段
`ipc$dispatch(...)` 的转发**。这不影响 hook（我们挂的是 ArtMethod 本体），但读代码时要
跳过这段样板，真正的分支都在它后面。

广告体系分三层，各自打各自的点：

| 层 | 目标 | 做法 |
|---|---|---|
| 开屏 | `homepage.view.activity.WelcomeActivity#requestMamaAndRtbSplash(boolean)` | 恒返回 `false` |
| 信息流 | `recommend.RecommendAdapter`（首页「为你推荐」）、`footer.adapter.sub.UGCRecommendAdapter`（详情页底部推荐） | 绑定阶段按数据判定，命中就 GONE + 高度压 0 |
| 悬浮 | `ads.view.float_view.red_package.AdRedPackFloatingBall*`（「看广告领红包」球） | 布局 inflate 时打标记并隐藏，贴窗口时拒绝 `addView` |
| 兜底 | `AdsActivity`、`SplashAdsPreviewDownloadActivity`、广告角标 | 广告页 onCreate 前 finish；小字号「广告/推广/赞助」命中即隐藏所在 item |

**开屏为什么选这个方法。** `requestMamaAndRtbSplash` 是 `WelcomeActivity` 里的唯一闸门：
返回 true 才会依次去请求 RTB、阿里妈妈、穿山甲竞价，返回 false 就是它自己那条「本次不展示
广告」的分支，调用方直接 `guoguo://go/home_page`。所以让这一处掉头，三家 SDK 的请求**根本
不会发出去**——比「拉回来再藏」更快，也没有 1s 起的 RTB 超时等待。热启动路径（`isHotLaunch`）
会由 `onResume` 里自带的 1.5s 兜底 handler 结束欢迎页，和 App 自己命中疲劳度的行为一致。

**信息流为什么不动数据。** 适配器的数据入口是 `setDataChange(code, list, …)`，看起来是
最正的切入点，但适配器内部还维护着一份与 `dataSource` 平行的下标表，从 `list` 里删元素会让
两边错位（删除、翻页定位都会跟着错）。所以改成只隐藏视图：不动任何数据结构，复用时由
`RecyclerView$Adapter#bindViewHolder`（`PUBLIC FINAL`，所有子类必经）在绑定前把上一轮的
隐藏状态清掉。

判定只认三方 SDK 的两种稳定特征：`templateCode` 命中 `feeds_sdk_server_bidding_ad` /
`fly_ad_third_party_*`，或 `adItemDetail.adSource` 是 `21`（优量汇）/`22`（穿山甲）、带
`dsp_name`。**自家商品位两个都不带**——注意 `fly_ad_goods` 这个值不能用来判广告：
`getItemViewType` 在 `templateCode` 为空时会自己补一个 `fly_ad_goods`，普通商品卡也带这个值。

**悬浮球为什么分两步。** 它把 `cn_ad_rp_floating_ball_layout` inflate 进一个自带的
FrameLayout，再把**整个容器**（不是球本身）`addView` 到 WindowManager。容器就是个普通
`FrameLayout`，按类名拦不到；只隐藏球又会留下「看不见但挡住触摸」的空窗（容器窗口还在，
触摸落在它的范围里就没了）。所以 inflate 命中布局名时给根视图打标记，`addView` 时检查
容器里有没有带标记的子视图，有就整个不上窗。布局名稳定，资源 id 会变。

悬浮球这条依赖 `android.view.WindowManagerImpl`（隐藏类，不在 `android.jar` 里）。真机若
报找不到该类，表现是「球看不见但有一小块点不动的区域」，其余功能不受影响。

**界面精简（按需去掉几块业务模块）**

| 位置 | 目标 | 做法 |
|---|---|---|
| 首页 | 金刚区（裹酱 / 万人团 / 欢乐赢红包 / 菜鸟回收 / 更多 那一行） | 这一行是 CubeX(DinamicX) 按服务端数据渲染的，没有可过滤的列表。绑定阶段按图标文案认出它所在的 `DXScrollerLayout`，再把 `DXNativeRecyclerView` → 外壳 → 外层 `DXRootView` 一路收到 CubeX 容器为止 |
| 首页 | 「大家都在逛」商品流 | 它就是 `CNRecommendView` 这一条 item，绑定时整条收掉 |
| 底部 tab | 「发现」 | 在 `NavigationSupport.newGetNavigationTabs` 的返回值里摘掉，剩下几个按 weight 自动均分 |
| 我的页 | 「热门活动」及它下面的所有模块 | 我的页整页是 UC WebView 的 H5，注入脚本从「热门活动」标题起把同级及后续兄弟节点全部藏掉 |

这里有两个必须记住的坑，都是实际踩出来的：

- **只藏图标行会留一块空白**。图标行的视图链是
  `DXNativeRecyclerView → DXNativeFrameLayout → DXRootView → CubeXLinerLayoutContainer`，
  后面每一层都还按 DX 自己的节点尺寸占着高度。只把行设 GONE，页面上就留下一块和图标区等高的
  页面背景色空白。要一路收掉直到 `CubeXLinerLayoutContainer`（不能再往上，那层装着搜索栏和四个大按钮）。
- **H5 里按祖先高度找「模块」会把整页藏没**。第一版从标题往上找一个高度 >120 的祖先当模块，
  结果那个祖先是整页容器，我的页直接白屏。现在只从标题往下藏同级/后续兄弟，并加了一条硬约束：
  单个节点高度超过视口 60% 的一律不动。

**没有拦的部分（有意为之）**：

- **激励视频**（任务中心「看广告领裹酱」、许愿免单那类）：用户主动触发，拦了只会变成
  「点了没反应 / 任务失败」，不算广告骚扰。
- **Rax/H5 页面里的广告位**：首页金刚区、我的页 banner 这类是动态 bundle 渲染，服务端下发
  什么就画什么，原生 hook 碰不到；要处理得先 dump 运行时的 JS bundle。
- **站内自售商品位**：卡片和普通商品长得一样，只有「广告」角标能区分，靠角标兜底那一层收。

## 限制与风险

- **仅客户端生效**。VIP 专享内容下发、播放鉴权、CDN 签名仍按真实账号权益，典型表现是「显示 VIP 但内容打不开 / 仍提示购买」。
- **整方法替换有副作用**。`returnConstant` 让原方法体完全不执行，其中的初始化、缓存写入一并被跳过，可能出现空指针或界面状态异常；闪退时优先怀疑返回 true 的状态查询。
- **版本脆弱**。混淆类最先失效；升级 App 后需重新核对方法签名。
- **合规风险**。修改会员/广告逻辑通常违反目标 App 用户协议，账号可能被风控或封禁。仅供个人学习研究，请勿分发或商用。