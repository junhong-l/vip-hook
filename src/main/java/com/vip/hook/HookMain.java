package com.vip.hook;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.TextView;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XC_MethodReplacement;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * 番茄小说 / 红果短剧 / 酷安 的本地改造模块。
 *
 * <p>三块互不影响的逻辑：
 * <ul>
 *   <li>番茄 / 红果：VIP 与去广告（PrivilegeManager 整方法替换）+ 底部 tab 移除；
 *       两者内容侧同源，类路径与方法签名一致，按包名决定去掉哪个 tab。</li>
 *   <li>酷安：广告卡片识别与移除（其 APK 为网易易盾加固，无法静态枚举类名，
 *       因此走「按广告标识隐藏卡片」+ 运行时类名扫描两条路）。</li>
 * </ul>
 *
 * <p>每个 hook 独立 try/catch：某条在目标版本中不存在时只失效这一条，不影响其余。
 */
public class HookMain implements IXposedHookLoadPackage {

    private static final String TAG = "[viphook] ";

    /** logcat tag：root 可以直接 `logcat -s viphook` 抓，不依赖框架的日志通道。 */
    private static final String LOG_TAG = "viphook";

    /** 编译期开关：release 版直接短路，不产生任何 logcat 输出，也不写文件。 */
    private static final boolean LOG = Config.LOG;

    /** debug 版额外落盘：LSPosed 2.x 不一定把模块日志写进 logcat，落盘最可靠。 */
    private static File sLogFile;

    private static void plog(String msg) {
        if (!LOG) {
            return;
        }
        try {
            XposedBridge.log(msg);
        } catch (Throwable ignored) {
            // 某些框架版本下桥接日志会抛，别让它影响 hook
        }
        // logcat 是 root 能直接读的通道，比落盘更可靠
        try {
            android.util.Log.e(LOG_TAG, msg);
        } catch (Throwable ignored) {
        }
        File file = sLogFile;
        if (file == null) {
            return;
        }
        try (java.io.FileOutputStream out = new java.io.FileOutputStream(file, true)) {
            out.write((System.currentTimeMillis() + " " + msg + "\n").getBytes("UTF-8"));
        } catch (Throwable ignored) {
            // 落盘失败不影响 hook
        }
    }

    /** 目标包名。 */
    private static final String PKG_FANQIE = "com.dragon.read";
    private static final String PKG_HONGGUO = "com.phoenix.read";
    private static final String PKG_COOLAPK = "com.coolapk.market";
    private static final String PKG_PIPIXIA = "com.sup.android.superb";

    private static final String[] TARGET_PACKAGES = {
            PKG_FANQIE,
            PKG_HONGGUO,
            PKG_COOLAPK,
            PKG_PIPIXIA
    };

    /**
     * VIP 判定类的候选。老 UI 用 PrivilegeManager，番茄 7.4.x 的新 UI（KMP/Compose）
     * 换成了 kmp.vip.impl.privilege.v —— 两个都要挂。
     */
    private static final String[] PRIVILEGE_CLASSES = {
            "com.dragon.read.component.biz.impl.privilege.PrivilegeManager",
            "com.phoenix.read.component.biz.impl.privilege.PrivilegeManager",
            "com.dragon.read.kmp.vip.impl.privilege.v",
            "com.dragon.read.kmp.vip.impl.privilege.x"
    };

    /** 混淆类中的广告/权益判断，随版本改名，失配即静默跳过。 */
    private static final String[] AD_JUDGE_CLASSES = {
            "iv5.a"
    };

    /* ==================== 底部 tab ==================== */

    /** 底部 tab 的落库入口：番茄是 m5，红果是 b5；两者同名混淆类会撞名，按方法签名再校验。 */
    private static final String[] TAB_MANAGER_CLASSES = {
            "com.dragon.read.pages.main.m5",
            "com.dragon.read.pages.main.b5"
    };
    private static final String TAB_DATA_CLASS = "com.dragon.read.rpc.model.BookStoreAlignmentData";

    /** BottomTabBarItemType 中要移除的枚举名，按包名区分。 */
    private static final String TAB_LUCKY_BENEFIT = "LuckyBenefit"; // 赚钱
    private static final String TAB_SHOP_MALL = "ShopMall";         // 商城

    /**
     * 酷安广告卡片上的标识文案前缀。
     *
     * <p>实际角标不一定是纯「广告」，常见还有「广告·京东」「推广」「赞助」，
     * 所以按前缀匹配 + 长度兜底，避免误伤正文里的同一个词。
     */
    private static final String[] AD_LABEL_PREFIXES = {"广告", "推广", "赞助"};

    /** 英文角标只认独立单词（AD / Ad），避免命中 ADB 之类。 */
    private static final String[] AD_LABEL_WORDS = {"AD", "ADS"};

    /** 广告标识通常是小号角标，超过这个字号就不当作标识。 */
    private static final float AD_LABEL_MAX_SP = 13f;

    /** 隐藏失败后的重试次数（每帧 48ms，合计约 0.6 秒）。 */
    private static final int HIDE_RETRIES = 12;

    /** 酷安原生广告控件所在的包：这类容器不进 RecyclerView 就没有角标文字可匹配，只能按类隐藏。 */
    private static final String AD_VIEW_PACKAGE = "com.coolapk.market.view.ad.";

    /** 广告判定/推广卡相关类：debug 版对其中含 ad/promo 的方法做调用观察，用来定位「推广卡片」的判定点。 */
    private static final Set<String> AD_MODEL_CLASSES = new HashSet<>(java.util.Arrays.asList(
            "com.coolapk.market.view.ad.EntityAdHelper",
            "com.coolapk.market.view.ad.scope.ScopeAdManager",
            "com.coolapk.market.view.ad.CoolapkFeedAdType",
            "com.coolapk.market.model.Card"
    ));

    /* -------- 酷安广告页 / 列表相关 -------- */

    /** 开屏广告页：独立 Activity，Launcher 仍是 MainActivity。 */
    private static final String CLS_SPLASH_AD_ACTIVITY = "com.coolapk.market.view.splash.SplashAdActivity";

    /** 插屏广告页。 */
    private static final String CLS_INTERSTITIAL_AD_ACTIVITY =
            "com.coolapk.market.view.ad.interstitial.InterstitialAdActivity";

    /** 主界面。 */
    private static final String CLS_MAIN_ACTIVITY = "com.coolapk.market.view.main.MainActivity";

    /**
     * 内嵌开屏：MainActivity 的 {@code main_splash_ad} 容器里承载的开屏 Fragment（16.6+）。
     *
     * <p>它才是 16.7.x「看不见但一滑就跳广告页」的来源：只把容器设 GONE 并不会结束
     * Fragment 的生命周期，SDK 的滑动手势仍然挂着，上滑就会打开落地页。
     */
    private static final String CLS_SPLASH_AD_FRAGMENT =
            "com.coolapk.market.view.splash.SplashAdFragment";

    /** androidx Fragment 基类，用来确认运行时加载到的确实是 Fragment。 */
    private static final String CLS_ANDROIDX_FRAGMENT = "androidx.fragment.app.Fragment";

    /** 宿主自己的开屏关闭通道：FragmentManager.setFragmentResult("SplashAd", {FINISH_REASON: ...})。 */
    private static final String FRAGMENT_RESULT_KEY = "SplashAd";
    private static final String FRAGMENT_RESULT_EXTRA = "FINISH_REASON";

    /** 倒计时自然结束时的原生关闭原因，宿主两个监听方都只读取它做日志后 finish/清理。 */
    private static final String FRAGMENT_RESULT_REASON = "sdk_should_go_main";

    /** androidx 列表适配器基类，用来在绑定前复位 item 可见性。 */
    private static final String CLS_RV_ADAPTER = "androidx.recyclerview.widget.RecyclerView$Adapter";

    /** 标记 RecyclerView item 根视图用的 tag key（任意整型，避开 App 自身资源 id）。 */
    private static final int TAG_ITEM_ROOT = 0x76697068;

    /** 记录 item 原始高度，用于隐藏后压成 0 再在下次绑定时还原。 */
    private static final int TAG_ORIG_H = 0x76697069;

    private static volatile boolean sAdapterHooked = false;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (lpparam == null || !isTarget(lpparam.packageName)) {
            return;
        }

        ClassLoader cl = lpparam.classLoader;
        String pkg = lpparam.packageName;
        int hooked = 0;

        if (LOG) {
            try {
                android.content.pm.ApplicationInfo info =
                        (android.content.pm.ApplicationInfo) lpparam.appInfo;
                if (info != null && info.dataDir != null) {
                    sLogFile = new File(info.dataDir, "viphook.log");
                }
            } catch (Throwable ignored) {
                // 拿不到 dataDir 就只走 logcat
            }
        }

        if (PKG_COOLAPK.equals(pkg)) {
            hooked += hookCoolapkAds();
            plog(TAG + pkg + " 已加载，广告相关 hook 数=" + hooked);
            return;
        }

        if (PKG_PIPIXIA.equals(pkg)) {
            hooked += hookPipixia(cl);
            plog(TAG + pkg + " 已加载，皮皮虾 hook 数=" + hooked);
            return;
        }

        Class<?> privilege = null;
        for (String name : PRIVILEGE_CLASSES) {
            Class<?> c = findFirstClass(cl, new String[]{name});
            if (c != null) {
                privilege = c;
                hooked += hookPrivilege(c);
            }
        }

        for (String name : AD_JUDGE_CLASSES) {
            Class<?> adJudge = findFirstClass(cl, new String[]{name});
            if (adJudge != null && hook(adJudge, "a", Boolean.TRUE, String.class)) {
                hooked++;
            }
        }

        hooked += hookTabRemoval(cl, pkg);

        plog(TAG + pkg + " 已加载，生效 hook 数=" + hooked
                + (privilege == null ? "（未找到 PrivilegeManager，版本可能不兼容）" : ""));
    }

    private static boolean isTarget(String packageName) {
        if (packageName == null) {
            return false;
        }
        for (String target : TARGET_PACKAGES) {
            if (target.equals(packageName)) {
                return true;
            }
        }
        return false;
    }

    private static Class<?> findFirstClass(ClassLoader cl, String[] candidates) {
        for (String candidate : candidates) {
            try {
                return XposedHelpers.findClass(candidate, cl);
            } catch (Throwable ignored) {
                // 该类不在当前 App 中，继续尝试下一个候选
            }
        }
        return null;
    }

    /* ==================== 番茄 / 红果：底部 tab 移除 ==================== */

    /**
     * 从底部 tab 配置里剔除指定项。
     *
     * <p>配置来自服务端下发的 {@code BookStoreAlignmentData}，{@code tabBarList} 是
     * {@code BottomTabBarItemData} 列表（含 tabType），{@code tabBarTypes} 是兜底的枚举列表。
     * 在 {@code m5.p()} 落库之前改写，后续所有下游（角标、预加载、页面切换）都看不到被移除的 tab。
     */
    private static int hookTabRemoval(ClassLoader cl, String pkg) {
        String banned = PKG_HONGGUO.equals(pkg) ? TAB_SHOP_MALL : TAB_LUCKY_BENEFIT;

        if (findFirstClass(cl, new String[]{TAB_DATA_CLASS}) == null) {
            plog(TAG + pkg + " 未找到 BookStoreAlignmentData，跳过 tab 移除");
            return 0;
        }

        int hooked = 0;
        for (String name : TAB_MANAGER_CLASSES) {
            Class<?> manager;
            try {
                manager = XposedHelpers.findClass(name, cl);
            } catch (Throwable ignored) {
                continue;
            }
            // 同名混淆类可能只是 lambda 占位，必须按「入参是 BookStoreAlignmentData」再确认
            for (Method m : manager.getDeclaredMethods()) {
                Class<?>[] types = m.getParameterTypes();
                if (types.length != 1 || !TAB_DATA_CLASS.equals(types[0].getName())) {
                    continue;
                }
                try {
                    // 注意：varargs 里不能再塞 Class[]，否则会被当成单个数组元素传给框架，
                    // 参数类型解析失败 → hook 静默失效。这里显式拼一个 Object[]。
                    Object[] hookArgs = new Object[types.length + 1];
                    System.arraycopy(types, 0, hookArgs, 0, types.length);
                    hookArgs[types.length] = new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args == null || param.args.length == 0 || param.args[0] == null) {
                                return;
                            }
                            try {
                                int removed = dropTab(param.args[0], banned);
                                if (removed > 0) {
                                    plog(TAG + pkg + " 已移除底部 tab: " + banned);
                                }
                            } catch (Throwable t) {
                                plog(TAG + "tab 移除失败: " + t);
                            }
                        }

                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            sanitizeStatic(manager, banned);
                        }
                    };
                    XposedHelpers.findAndHookMethod(manager, m.getName(), hookArgs);
                    hooked++;
                } catch (Throwable t) {
                    plog(TAG + "tab hook 失败 " + name + "#" + m.getName() + ": " + t);
                }
            }

            // m5/b5 的静态表是在 <clinit> 里写死的默认 tab 列表，q() 是 <clinit> 最后一步，
            // 服务端配置到达前 UI 读的就是它，必须在这里也清一遍。
            try {
                XposedHelpers.findAndHookMethod(manager, "q", new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        sanitizeStatic(manager, banned);
                    }
                });
                hooked++;
            } catch (Throwable ignored) {
                // 该版本没有 q()，只靠上面那层
            }
        }

        if (hooked == 0) {
            plog(TAG + pkg + " 未找到 tab 落库方法，跳过 tab 移除");
        }
        return hooked;
    }

    /** 过滤配置里的 tabBarList / tabBarTypes，返回移除条数。 */
    private static int dropTab(Object data, String banned) {
        int removed = 0;

        Object rawList = XposedHelpers.getObjectField(data, "tabBarList");
        if (rawList instanceof List) {
            List<Object> kept = new ArrayList<>();
            for (Object item : (List<?>) rawList) {
                if (item != null && banned.equals(tabTypeOf(item))) {
                    removed++;
                } else {
                    kept.add(item);
                }
            }
            if (removed > 0) {
                XposedHelpers.setObjectField(data, "tabBarList", kept);
            }
        }

        Object rawTypes = XposedHelpers.getObjectField(data, "tabBarTypes");
        if (rawTypes instanceof List) {
            List<Object> keptTypes = new ArrayList<>();
            for (Object type : (List<?>) rawTypes) {
                if (type != null && banned.equals(String.valueOf(type))) {
                    removed++;
                } else {
                    keptTypes.add(type);
                }
            }
            if (keptTypes.size() != ((List<?>) rawTypes).size()) {
                XposedHelpers.setObjectField(data, "tabBarTypes", keptTypes);
            }
        }

        return removed;
    }

    /**
     * 清掉类里的静态默认 tab 表（m5/b5 的 e、f）。
     *
     * <p>这两个表在 {@code <clinit>} 里就写死了「BookStore / BookCategory / LuckyBenefit / BookShelf / MyProfile」，
     * 服务端配置还没下发时 UI 读的就是它，所以必须在 {@code q()} 之后直接改内存里的列表。
     */
    private static void sanitizeStatic(Class<?> clazz, String banned) {
        for (String fieldName : new String[]{"e", "f"}) {
            try {
                Field field = clazz.getDeclaredField(fieldName);
                field.setAccessible(true);
                Object value = field.get(null);
                if (!(value instanceof List)) {
                    continue;
                }
                List<?> list = (List<?>) value;
                int before = list.size();
                Iterator<?> it = list.iterator();
                while (it.hasNext()) {
                    Object item = it.next();
                    if (item != null && banned.equals(String.valueOf(item))) {
                        it.remove();
                    }
                }
                if (list.size() != before) {
                    plog(TAG + "静态 tab 表(" + fieldName + ") 移除 " + banned
                            + "，剩余 " + list.size() + " 项");
                }
            } catch (Throwable ignored) {
                // 字段不存在或不可写，跳过
            }
        }
    }

    /** 取 BottomTabBarItemData.tabType 的枚举名。 */
    private static String tabTypeOf(Object item) {
        try {
            Object type = XposedHelpers.getObjectField(item, "tabType");
            return type == null ? null : String.valueOf(type);
        } catch (Throwable t) {
            return null;
        }
    }

    /* ==================== 酷安：广告移除 ==================== */

    /**
     * 酷安 16.7.3 的 classes.dex 是网易易盾的壳（仅 30 个 com.netease.nis.wrapper 类），
     * 真实业务类在运行时才解密，无法静态枚举广告模块。因此这里做两件事：
     *
     * <ol>
     *   <li>按「广告」角标隐藏信息流卡片——这类广告卡片一定有标识，命中即折叠整条 item；</li>
     *   <li>挂 ClassLoader，把运行时加载到的 com.coolapk.market 广告相关类名打出来，
     *       供下一版做精确 hook。</li>
     * </ol>
     */
    private static int hookCoolapkAds() {
        int n = 0;
        n += b(hookAdActivities());
        n += b(hookAdLabelHiding());
        n += b(hookAdClassDiscovery());
        return n;
    }

    /** 开屏广告容器：MainActivity 里的全屏 FrameLayout，独立 Activity 那套管不到它。 */
    private static volatile int sSplashAdId = 0;
    private static volatile boolean sSplashIdResolved = false;

    /**
     * 开屏 / 插屏广告页拦截。
     *
     * <p>酷安有两套开屏：
     * <ul>
     *   <li>独立 Activity（{@code SplashAdActivity}，Launcher 仍是 {@code MainActivity}）；</li>
     *   <li>直接挂在 MainActivity 布局里的全屏容器 {@code com.coolapk.market:id/main_splash_ad}，
     *       16.6+ 实际承载它的是 {@code SplashAdFragment}。</li>
     * </ul>
     *
     * <p>只把容器设 GONE 会把 Fragment 留在「已添加」状态：画面没了，但 SDK 的滑动手势
     * 仍然有效，上滑就打开广告落地页。所以这里分三层处理：广告 Activity 在 onCreate
     * 前 finish 并禁用窗口触摸、onResume 再兜一次、内嵌开屏走宿主自己的关闭通道
     * （见 {@link #hookSplashFragment}）。
     */
    private static boolean hookAdActivities() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onCreate", Bundle.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof Activity)) {
                        return;
                    }
                    Activity activity = (Activity) param.thisObject;
                    try {
                        if (!sSplashIdResolved) {
                            int id = activity.getResources()
                                    .getIdentifier("main_splash_ad", "id", PKG_COOLAPK);
                            sSplashAdId = id;
                            sSplashIdResolved = true;
                        }
                        if (sSplashAdId != 0) {
                            // 视觉兜底：真正结束开屏的是 FragmentResult，这里只保证在
                            // 关闭信号送达前用户看不到广告内容。
                            hideViewLater(activity, sSplashAdId, 0);
                            hideViewLater(activity, sSplashAdId, 400);
                            hideViewLater(activity, sSplashAdId, 1500);
                        }
                    } catch (Throwable ignored) {
                        // 资源解析失败不影响下面的广告 Activity 拦截
                    }
                }

                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof Activity)) {
                        return;
                    }
                    Activity activity = (Activity) param.thisObject;
                    if (isAdActivity(activity)) {
                        killAdActivity(activity, true);
                    }
                }
            });
            // 部分版本在 onCreate 里 finish 只是向 system_server 发请求，窗口仍会走到
            // onResume 并上屏；这里再兜一次，保证即使窗口活着也收不到滑动手势。
            XposedHelpers.findAndHookMethod(Activity.class, "onResume", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.thisObject instanceof Activity
                            && isAdActivity((Activity) param.thisObject)) {
                        killAdActivity((Activity) param.thisObject, false);
                    }
                }
            });
            // 广告容器可能被 App 重新置为可见，这里盯住 setVisibility
            XposedHelpers.findAndHookMethod(View.class, "setVisibility", int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    int splashId = sSplashAdId;
                    if (splashId == 0 || !(param.thisObject instanceof View)) {
                        return;
                    }
                    View view = (View) param.thisObject;
                    if (view.getId() != splashId) {
                        return;
                    }
                    if (param.args[0] instanceof Integer && (Integer) param.args[0] == View.GONE) {
                        return;
                    }
                    // 参数是 GONE 时不会进这个分支，所以不会递归
                    view.setVisibility(View.GONE);
                    plog(TAG + "已隐藏开屏广告容器");
                }
            });
            return true;
        } catch (Throwable t) {
            plog(TAG + "广告页 hook 失败: " + t);
            return false;
        }
    }

    /** 是否开屏/插屏广告页；用包名前缀覆盖后续版本新增的开屏 Activity。 */
    private static boolean isAdActivity(Activity activity) {
        String name = activity.getClass().getName();
        return CLS_SPLASH_AD_ACTIVITY.equals(name)
                || CLS_INTERSTITIAL_AD_ACTIVITY.equals(name)
                || name.startsWith("com.coolapk.market.view.splash.");
    }

    /**
     * 结束广告 Activity：先让窗口不可触摸，再 finish()。
     *
     * <p>只有它自己是任务根（被当作冷启动入口）时才补拉 MainActivity；从后台返回时
     * 它不是任务根，只 finish，用户会回到原来的页面。
     */
    private static void killAdActivity(Activity activity, boolean fromOnCreate) {
        String name = activity.getClass().getName();
        try {
            activity.getWindow().addFlags(
                    android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
        } catch (Throwable ignored) {
            // 窗口还没 attach 时忽略
        }
        if (fromOnCreate && CLS_SPLASH_AD_ACTIVITY.equals(name)) {
            try {
                if (activity.isTaskRoot()) {
                    Intent back = new Intent(Intent.ACTION_MAIN);
                    back.setClassName(activity, CLS_MAIN_ACTIVITY);
                    back.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                            | Intent.FLAG_ACTIVITY_CLEAR_TOP
                            | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                    activity.startActivity(back);
                }
            } catch (Throwable t) {
                plog(TAG + "拉起主界面失败: " + t);
            }
        }
        try {
            if (!activity.isFinishing()) {
                activity.finish();
            }
            activity.overridePendingTransition(0, 0);
        } catch (Throwable t) {
            plog(TAG + "结束广告页失败 " + name + ": " + t);
            return;
        }
        if (fromOnCreate) {
            plog(TAG + "已跳过广告页: " + name);
        }
    }

    /* -------- 内嵌开屏 SplashAdFragment -------- */

    private static final Set<String> HOOKED_SPLASH_FRAGMENTS = new HashSet<>();

    /** 同一个 Fragment 实例只发一次关闭信号（弱引用，随 Fragment 回收）。 */
    private static final Set<Object> DISMISSED_SPLASH_FRAGMENTS =
            Collections.newSetFromMap(new WeakHashMap<Object, Boolean>());

    private static volatile Handler sMainHandler;

    private static Handler mainHandler() {
        Handler handler = sMainHandler;
        if (handler == null) {
            synchronized (HookMain.class) {
                if (sMainHandler == null) {
                    sMainHandler = new Handler(Looper.getMainLooper());
                }
                handler = sMainHandler;
            }
        }
        return handler;
    }

    /**
     * 给内嵌开屏 Fragment 挂生命周期钩子。
     *
     * <p>不靠隐藏视图，而是在 Fragment 真正进入视图生命周期后，用宿主自己的
     * FragmentResult 通道通知宿主结束开屏：
     * {@code setFragmentResult("SplashAd", {FINISH_REASON: "sdk_should_go_main"})}。
     * MainActivity / SplashAdActivity 收到后会按正常流程移除 Fragment 并继续主界面，
     * SDK 挂在 Fragment 上的滑动手势也随之消失，不会再出现「画面没了但一滑跳广告页」。
     */
    private static boolean hookSplashFragment(Class<?> clazz) {
        final Class<?> fragmentClass = clazz;
        synchronized (HOOKED_SPLASH_FRAGMENTS) {
            if (!HOOKED_SPLASH_FRAGMENTS.add(fragmentClass.getName())) {
                return true;
            }
        }
        // 确认它是 androidx Fragment，避免同名类误伤
        try {
            Class<?> base = Class.forName(CLS_ANDROIDX_FRAGMENT, false,
                    fragmentClass.getClassLoader());
            if (!base.isAssignableFrom(fragmentClass)) {
                plog(TAG + "开屏 Fragment 跳过：不是 androidx Fragment");
                return false;
            }
        } catch (Throwable ignored) {
            // 拿不到基类时继续按方法签名尝试
        }

        Method lifecycle = null;
        String lifecycleName = null;
        try {
            lifecycle = fragmentClass.getDeclaredMethod("onViewCreated", View.class, Bundle.class);
            lifecycleName = "onViewCreated";
        } catch (Throwable ignored) {
            // 没有覆写时退到 onResume
        }
        if (lifecycle == null) {
            try {
                lifecycle = fragmentClass.getDeclaredMethod("onResume");
                lifecycleName = "onResume";
            } catch (Throwable ignored) {
                // 两个入口都没有，放弃
            }
        }
        if (lifecycle == null) {
            plog(TAG + "开屏 Fragment 没有可用的生命周期方法，跳过");
            return false;
        }
        try {
            XposedBridge.hookMethod(lifecycle, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object fragment = param.thisObject;
                    if (fragment == null || fragment.getClass() != fragmentClass) {
                        return;
                    }
                    dismissSplashFragment(fragment);
                }
            });
            plog(TAG + "内嵌开屏已接管: " + fragmentClass.getName() + "#" + lifecycleName);
            return true;
        } catch (Throwable t) {
            plog(TAG + "内嵌开屏 hook 失败: " + t);
            return false;
        }
    }

    /** 在 Fragment 生命周期跑完之后，用宿主原生通道发一次关闭信号。 */
    private static void dismissSplashFragment(final Object fragment) {
        synchronized (DISMISSED_SPLASH_FRAGMENTS) {
            if (!DISMISSED_SPLASH_FRAGMENTS.add(fragment)) {
                return;
            }
        }
        mainHandler().post(new Runnable() {
            @Override
            public void run() {
                boolean sent = false;
                try {
                    Object added = fragment.getClass().getMethod("isAdded").invoke(fragment);
                    if (!Boolean.TRUE.equals(added)) {
                        plog(TAG + "开屏 Fragment 已不在宿主中，无需关闭");
                        return;
                    }
                    Object fm = fragment.getClass()
                            .getMethod("getParentFragmentManager").invoke(fragment);
                    if (fm == null) {
                        return;
                    }
                    Bundle result = new Bundle();
                    result.putString(FRAGMENT_RESULT_EXTRA, FRAGMENT_RESULT_REASON);
                    fm.getClass().getMethod("setFragmentResult", String.class, Bundle.class)
                            .invoke(fm, FRAGMENT_RESULT_KEY, result);
                    sent = true;
                    plog(TAG + "已发送开屏关闭信号（宿主原生通道）");
                } catch (Throwable t) {
                    plog(TAG + "开屏关闭信号发送失败: " + t);
                }
                if (!sent) {
                    removeSplashFragment(fragment);
                    return;
                }
                // 宿主正常会立刻移除 Fragment；1.5 秒后还在，说明关闭信号没被消费，
                // 这里直接移除，避免开屏的滑动/摇一摇手势继续吃触摸。
                mainHandler().postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Object added = fragment.getClass().getMethod("isAdded").invoke(fragment);
                            if (Boolean.TRUE.equals(added)) {
                                removeSplashFragment(fragment);
                            }
                        } catch (Throwable ignored) {
                            // Fragment 已回收或不可读，无需处理
                        }
                    }
                }, 1500);
            }
        });
    }

    /** 兜底：直接移除开屏 Fragment（只在宿主没有响应 FragmentResult 时调用）。 */
    private static void removeSplashFragment(Object fragment) {
        try {
            Object fm = fragment.getClass()
                    .getMethod("getParentFragmentManager").invoke(fragment);
            Class<?> base = Class.forName(CLS_ANDROIDX_FRAGMENT, false,
                    fragment.getClass().getClassLoader());
            Object transaction = fm.getClass().getMethod("beginTransaction").invoke(fm);
            transaction.getClass().getMethod("remove", base).invoke(transaction, fragment);
            transaction.getClass().getMethod("commitAllowingStateLoss").invoke(transaction);
            plog(TAG + "宿主未响应关闭信号，已直接移除开屏 Fragment");
        } catch (Throwable t) {
            plog(TAG + "直接移除开屏 Fragment 失败: " + t);
        }
    }

    private static void hideViewLater(final Activity activity, final int id, final long delayMs) {
        final Runnable hide = new Runnable() {
            @Override
            public void run() {
                try {
                    View view = activity.findViewById(id);
                    if (view != null && view.getVisibility() != View.GONE) {
                        view.setVisibility(View.GONE);
                        plog(TAG + "已隐藏开屏广告容器: " + view.getClass().getName());
                    }
                } catch (Throwable ignored) {
                }
            }
        };
        if (delayMs <= 0) {
            activity.getWindow().getDecorView().post(hide);
        } else {
            activity.getWindow().getDecorView().postDelayed(hide, delayMs);
        }
    }

    /** 命中「广告」角标时，把所在的 RecyclerView item 折叠掉。 */
    private static boolean hookAdLabelHiding() {
        int n = 0;
        // TextView 的单参 setText 最终都会走两参版本（char[] / int 版本同理），
        // 所以挂两参就能覆盖数据绑定、自定义控件里显式传 BufferType 的调用——
        // 之前只挂单参，穿山甲那类 SDK 自己设文案的角标就漏了。
        try {
            XposedHelpers.findAndHookMethod(TextView.class, "setText",
                    CharSequence.class, TextView.BufferType.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (param.thisObject instanceof TextView && param.args[0] instanceof CharSequence) {
                                onPossibleAdLabel((TextView) param.thisObject, param.args[0].toString());
                            }
                        }
                    });
            n++;
        } catch (Throwable t) {
            plog(TAG + "广告标识 hook 失败(setText/CharSequence): " + t);
        }
        return n > 0;
    }

    /** 角标文案命中后统一处理：判定 → 定位 → 隐藏。 */
    private static void onPossibleAdLabel(TextView label, String text) {
        if (text == null) {
            return;
        }
        // 推广卡片没有「广告」字样，只能靠 CTA 按钮识别：action_view 上的「去看看 / 立即领取」
        if (isPromoCta(label, text)) {
            if (!hideCardOf(label)) {
                scheduleHide(label, HIDE_RETRIES);
            }
            return;
        }
        if (!isAdLabel(text)) {
            if (LOG && looksLikeAdWord(text)) {
                plog(TAG + "疑似广告文案但未命中规则: [" + text + "] size="
                        + textSizeSp(label) + "sp " + label.getClass().getName());
            }
            return;
        }
        if (!isSmallLabel(label)) {
            if (LOG) {
                plog(TAG + "广告文案但字号过大已忽略: [" + text + "] " + textSizeSp(label)
                        + "sp（阈值 " + AD_LABEL_MAX_SP + "）");
            }
            return;
        }
        if (!hideCardOf(label)) {
            scheduleHide(label, HIDE_RETRIES);
        }
    }

    /** 推广卡 CTA 文案。 */
    private static final String[] PROMO_CTAS = {"去看看", "立即领取", "去领取", "去参与", "去看看 >"};

    /**
     * 酷安的「推广卡片」（帖子页里那种「酷安专属优惠 / 去看看」）没有广告角标，
     * 唯一的稳定特征是 {@code com.coolapk.market:id/action_view} 上的引导按钮，
     * 所以按「资源 id 名 + 文案」判定，避免误伤正文。
     */
    private static boolean isPromoCta(TextView label, String raw) {
        String text = raw.trim();
        if (text.length() > 8) {
            return false;
        }
        boolean cta = false;
        for (String candidate : PROMO_CTAS) {
            if (text.equals(candidate) || text.startsWith(candidate)) {
                cta = true;
                break;
            }
        }
        if (!cta) {
            return false;
        }
        return "action_view".equals(idName(label, label.getId()));
    }

    /** 资源 id 名缓存：getResourceEntryName 每次都查一遍太慢，按 id 缓存。 */
    private static final Map<Integer, String> ID_NAMES = new HashMap<>();

    private static String idName(TextView tv, int id) {
        if (id == 0) {
            return null;
        }
        synchronized (ID_NAMES) {
            if (ID_NAMES.containsKey(id)) {
                return ID_NAMES.get(id);
            }
        }
        String name = null;
        try {
            name = tv.getResources().getResourceEntryName(id);
        } catch (Throwable ignored) {
            // 非本包资源或已失效
        }
        synchronized (ID_NAMES) {
            ID_NAMES.put(id, name == null ? "" : name);
        }
        return name;
    }

    private static boolean looksLikeAdWord(String raw) {
        String text = raw.trim();
        if (text.isEmpty() || text.length() > 12) {
            return false;
        }
        return text.contains("广告") || text.contains("推广") || text.contains("赞助")
                || text.toUpperCase(Locale.US).contains("AD");
    }

    private static float textSizeSp(TextView tv) {
        try {
            Context ctx = tv.getContext();
            return ctx == null ? -1f : tv.getTextSize() / ctx.getResources().getDisplayMetrics().scaledDensity;
        } catch (Throwable t) {
            return -1f;
        }
    }

    /**
     * 广告角标判定：前缀匹配「广告 / 推广 / 赞助」，英文只认独立单词。
     * 长度限制是为了避免「广告位招租」这类正文被误伤。
     */
    private static boolean isAdLabel(String raw) {
        if (raw == null) {
            return false;
        }
        String text = raw.trim();
        if (text.isEmpty() || text.length() > 8) {
            return false;
        }
        for (String prefix : AD_LABEL_PREFIXES) {
            if (text.startsWith(prefix)) {
                return true;
            }
        }
        String upper = text.toUpperCase(Locale.US);
        for (String word : AD_LABEL_WORDS) {
            if (upper.equals(word)) {
                return true;
            }
            if (upper.startsWith(word) && upper.length() > word.length()) {
                char next = upper.charAt(word.length());
                if (next == ' ' || next == '·' || next == '-' || next == '|' || next == ':' || next == '：') {
                    return true;
                }
            }
        }
        return false;
    }

    /** item 还没挂到 RecyclerView 上时，隔几帧再试，避免预取阶段漏掉。 */
    private static void scheduleHide(final View target, final int retries) {
        target.post(new Runnable() {
            @Override
            public void run() {
                if (hideCardOf(target)) {
                    return;
                }
                if (retries <= 0) {
                    if (LOG) {
                        plog(TAG + "广告视图定位失败，父链: " + describeChain(target));
                    }
                    return;
                }
                target.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        scheduleHide(target, retries - 1);
                    }
                }, 48);
            }
        });
    }

    /** 日志用：把目标视图往上 12 层的类名拼出来，方便定位该藏哪一层。 */
    private static String describeChain(View view) {
        StringBuilder sb = new StringBuilder(view.getClass().getName());
        View current = view;
        for (int depth = 0; depth < 12; depth++) {
            ViewParent parent = current.getParent();
            if (!(parent instanceof View)) {
                sb.append(" -> <end>");
                break;
            }
            current = (View) parent;
            sb.append(" -> ").append(current.getClass().getName());
        }
        return sb.toString();
    }

    /** 广告角标是小字，正文碰巧出现「广告」二字的不会被误判。 */
    private static boolean isSmallLabel(TextView tv) {
        Context ctx = tv.getContext();
        if (ctx == null) {
            return false;
        }
        float sp = tv.getTextSize() / ctx.getResources().getDisplayMetrics().scaledDensity;
        return sp <= AD_LABEL_MAX_SP;
    }

    /**
     * 从角标向上找到这条 item 的根视图并隐藏。
     *
     * <p>优先用 adapter 绑定阶段打上的标记直接命中 item 根视图（预取时 item 还没挂到
     * RecyclerView，父链是断的，光靠向上找 RecyclerView 会漏）；拿不到标记再退化成
     * 「向上找到 RecyclerView 的直接子 View」。只改可见性，不再动 LayoutParams——
     * 改高度会跟着复用的 holder 一起流转，导致普通卡片变空白。
     *
     * @return 是否成功定位并处理
     */
    private static boolean hideCardOf(View label) {
        try {
            View item = null;
            View current = label;
            for (int depth = 0; depth < 16 && current != null; depth++) {
                Object tag = current.getTag(TAG_ITEM_ROOT);
                if (tag instanceof View) {
                    item = (View) tag;
                    break;
                }
                ViewParent parent = current.getParent();
                if (!(parent instanceof View)) {
                    break;
                }
                View parentView = (View) parent;
                String parentName = parentView.getClass().getName();
                if (parentName.contains("RecyclerView") || parentName.contains("AbsListView")) {
                    item = current;
                    break;
                }
                current = parentView;
            }
            if (item == null || item == label) {
                return false;
            }
            if (item.getVisibility() == View.GONE) {
                return true;
            }
            item.setVisibility(View.GONE);
            // 只设 GONE 时，GridView / 部分列表仍会为该 item 保留原本的高度，
            // 表现为去掉了广告却留下大片空白。这里同时把高度压成 0，
            // 下次绑定时由 bindViewHolder 的 before 钩子还原（见 bind 钩子里的 TAG_ORIG_H）。
            try {
                ViewGroup.LayoutParams lp = item.getLayoutParams();
                if (lp != null) {
                    Object original = item.getTag(TAG_ORIG_H);
                    if (original == null) {
                        item.setTag(TAG_ORIG_H, lp.height);
                    }
                    lp.height = 0;
                    item.setLayoutParams(lp);
                }
            } catch (Throwable ignored) {
                // 拿不到 LayoutParams 时只保留 GONE
            }
            plog(TAG + "已隐藏广告卡片: " + item.getClass().getName());
            return true;
        } catch (Throwable t) {
            plog(TAG + "隐藏广告卡片失败: " + t);
            return false;
        }
    }

    /**
     * 运行时侦察 + 列表绑定钩子。
     *
     * <p>酷安是易盾壳，真实类在运行时才解密，所以只能在 {@code ClassLoader.loadClass}
     * 拿到类的那一刻再挂：用它对 {@code RecyclerView$Adapter} 做「绑定前复位」，
     * 保证被隐藏的 item 在回收复用后能恢复可见，不会把普通卡片一起吞掉。
     */
    private static boolean hookAdClassDiscovery() {
        try {
            XposedHelpers.findAndHookMethod(ClassLoader.class, "loadClass", String.class,
                    new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object arg = param.args[0];
                            if (!(arg instanceof String)) {
                                return;
                            }
                            String name = (String) arg;
                            if (CLS_SPLASH_AD_FRAGMENT.equals(name)) {
                                Object result = param.getResult();
                                if (result instanceof Class) {
                                    hookSplashFragment((Class<?>) result);
                                }
                                return;
                            }
                            if (CLS_RV_ADAPTER.equals(name)) {
                                Object result = param.getResult();
                                if (result instanceof Class) {
                                    hookAdapterClass((Class<?>) result);
                                }
                                return;
                            }
                            if (name.startsWith(AD_VIEW_PACKAGE)) {
                                Object result = param.getResult();
                                if (result instanceof Class) {
                                    Class<?> clazz = (Class<?>) result;
                                    if (View.class.isAssignableFrom(clazz)) {
                                        hookAdViewClass(clazz);
                                    }
                                }
                                return;
                            }
                            if (LOG && AD_MODEL_CLASSES.contains(name)) {
                                Object result = param.getResult();
                                if (result instanceof Class) {
                                    hookAdModelClass((Class<?>) result);
                                }
                                return;
                            }
                            if (!LOG || !name.startsWith("com.coolapk.market")) {
                                return;
                            }
                            String lower = name.toLowerCase(Locale.US);
                            if (!lower.contains("ad") || lower.contains("adapter")
                                    || lower.contains("load") || lower.contains("shadow")
                                    || lower.contains("head") || lower.contains("read")) {
                                return;
                            }
                            Object result = param.getResult();
                            if (!(result instanceof Class)) {
                                return;
                            }
                            logAdClass((Class<?>) result);
                        }
                    });
            return true;
        } catch (Throwable t) {
            plog(TAG + "广告类扫描 hook 失败: " + t);
            return false;
        }
    }

    /**
     * 给 {@code RecyclerView.Adapter#bindViewHolder} 挂复位逻辑：
     * 绑定前把 item 根视图恢复可见并打上标记，广告角标命中时 {@link #hideCardOf} 再把它藏掉。
     * 复位放在绑定前，所以只会影响「本该显示」的卡片，不会残留上一轮的状态。
     *
     * <p>必须挂 {@code bindViewHolder} 而不是 {@code onBindViewHolder}：后者每个 Adapter
     * 子类都会覆写，挂在基类上永远不会被调用到；{@code bindViewHolder} 是 final 的公共入口，
     * 所有子类都从这里进。
     */
    private static void hookAdapterClass(Class<?> adapter) {
        if (sAdapterHooked) {
            return;
        }
        synchronized (HookMain.class) {
            if (sAdapterHooked) {
                return;
            }
            Method target = null;
            for (String name : new String[]{"bindViewHolder", "onBindViewHolder"}) {
                for (Method m : adapter.getDeclaredMethods()) {
                    if (!name.equals(m.getName())) {
                        continue;
                    }
                    Class<?>[] types = m.getParameterTypes();
                    if (types.length == 2 && types[1] == int.class) {
                        target = m;
                        break;
                    }
                }
                if (target != null) {
                    break;
                }
            }
            if (target == null) {
                return;
            }
            try {
                XposedBridge.hookMethod(target, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            Object holder = param.args[0];
                            if (holder == null) {
                                return;
                            }
                            Object itemView = XposedHelpers.getObjectField(holder, "itemView");
                            if (!(itemView instanceof View)) {
                                return;
                            }
                            View view = (View) itemView;
                            view.setTag(TAG_ITEM_ROOT, view);
                            if (view.getVisibility() != View.VISIBLE) {
                                view.setVisibility(View.VISIBLE);
                            }
                        } catch (Throwable ignored) {
                            // 单个 holder 复位失败不影响绑定
                        }
                    }
                });
                sAdapterHooked = true;
                plog(TAG + "列表绑定复位已挂载: " + target);
            } catch (Throwable t) {
                plog(TAG + "列表绑定复位挂载失败: " + t);
            }
        }
    }

    /**
     * 酷安原生广告控件的构造钩子。
     *
     * <p>穿山甲 / TopOn 的原生广告卡片由酷安自己的容器控件承载（`view.ad.*` 下的 View），
     * 里面那枚「广告 · 穿山甲·今日推荐」角标是 SDK 画的，不一定走 TextView，
     * 光靠文本匹配会整卡漏掉。这里在容器创建时就把它所在的列表 item 一起隐藏。
     */
    private static void hookAdViewClass(Class<?> clazz) {
        if (!HOOKED_AD_VIEWS.add(clazz.getName())) {
            return;
        }
        for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
            try {
                XposedBridge.hookMethod(ctor, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (!(param.thisObject instanceof View)) {
                            return;
                        }
                        View view = (View) param.thisObject;
                        plog(TAG + "广告控件已创建: " + view.getClass().getName());
                        if (!hideCardOf(view)) {
                            scheduleHide(view, HIDE_RETRIES);
                        }
                    }
                });
            } catch (Throwable ignored) {
                // 单个构造函数挂不上不影响其它
            }
        }
    }

    private static final Set<String> HOOKED_AD_MODELS = new HashSet<>();

    private static int sModelLogCount = 0;

    /**
     * debug 版观察：把广告判定类里方法名含 ad / promo / sponsor 的调用连同返回值打到日志，
     * 用来找出「推广卡片」到底由哪一层判定（这些类都是运行时才解密出来的，只能这样反推）。
     */
    private static synchronized void hookAdModelClass(Class<?> clazz) {
        if (!HOOKED_AD_MODELS.add(clazz.getName())) {
            return;
        }
        for (Method m : clazz.getDeclaredMethods()) {
            String lower = m.getName().toLowerCase(Locale.US);
            if (!lower.contains("ad") && !lower.contains("promo") && !lower.contains("sponsor")) {
                continue;
            }
            final String label = clazz.getSimpleName() + "#" + m.getName();
            try {
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        synchronized (HookMain.class) {
                            if (sModelLogCount > 300) {
                                return;
                            }
                            sModelLogCount++;
                        }
                        Object result = null;
                        try {
                            result = param.getResult();
                        } catch (Throwable ignored) {
                        }
                        plog(TAG + "观察 " + label + " -> " + result);
                    }
                });
            } catch (Throwable ignored) {
                // 单个方法挂不上不影响其它
            }
        }
    }

    private static final Set<String> HOOKED_AD_VIEWS = new HashSet<>();

    private static final Set<String> LOGGED_CLASSES = new HashSet<>();

    private static void logAdClass(Class<?> clazz) {
        synchronized (LOGGED_CLASSES) {
            if (!LOGGED_CLASSES.add(clazz.getName()) || LOGGED_CLASSES.size() > 200) {
                return;
            }
        }
        StringBuilder sb = new StringBuilder(TAG + "广告类: ").append(clazz.getName());
        try {
            for (Method m : clazz.getDeclaredMethods()) {
                sb.append("\n    ").append(m.getName()).append("()");
            }
        } catch (Throwable ignored) {
        }
        plog(sb.toString());
    }

    /* ==================== 皮皮虾：广告 / 福利 tab / 红包挂件 ==================== */

    /** 信息流响应，data 是 List<AbsFeedCell>；广告 cell 都在 bean.ad 包下。 */
    private static final String CLS_PPX_FEED_RESPONSE =
            "com.sup.android.mi.feed.repo.bean.FeedResponse";

    /** 广告 cell 的包前缀（AdFeedCell / AdFeedLiveCell）。 */
    private static final String PPX_AD_CELL_PREFIX = "com.sup.android.mi.feed.repo.bean.ad.";

    /** 底部 tab 的 TabHost 包装类，a(FragmentActivity, List<TabEntry>) 里逐项创建 tab。 */
    private static final String CLS_PPX_TAB_HOST = "com.sup.android.base.main.bottom.b";

    /** “福利”tab 的 tag，标题是 R.string.tab_fuli。 */
    private static final String PPX_TAB_TASK = "task";

    /** 开屏广告页。 */
    private static final String CLS_PPX_SPLASH_ACTIVITY =
            "com.sup.android.superb.m_ad.view.SplashAdActivity";

    /** 右上角红包挂件的三条继承体系；具体子类在 dex 里都是单字母混淆名。 */
    private static final String[] PPX_PENDANT_BASES = {
            // AbsLuckyDogPendantView：LuckyDogPendantView / LuckyPendantView（详情页常见）
            "com.bytedance.ug.sdk.luckydog.api.task.pendant.b",
            // AbsLuckyDogCounterPendantView：LuckyCounterPendantView（首页计数挂件）
            "com.bytedance.ug.sdk.luckydog.api.task.pendant.a",
            // AbsNormalTimerTaskPendantView：LuckyCommonPendantView（通用计时挂件）
            "com.bytedance.ug.sdk.luckydog.task.tasktimer.view.a",
            // 源码名兜底：未混淆的版本直接按名字找
            "com.bytedance.ug.sdk.luckydog.api.task.pendant.AbsLuckyDogPendantView",
            "com.bytedance.ug.sdk.luckydog.api.task.pendant.AbsLuckyDogCounterPendantView",
            "com.bytedance.ug.sdk.luckydog.task.tasktimer.view.AbsNormalTimerTaskPendantView"
    };

    /**
     * 右上角红包挂件：按**基类**挂构造函数，覆盖首页、详情页、帖子内所有子类。
     *
     * <p>具体挂件类（LuckyCounterPendantView / LuckyDogPendantView / LuckyPendantView /
     * LuckyCommonPendantView）都继承这三条基类之一，子类构造时一定会走基类构造，
     * 所以不需要逐个枚举具体类。创建后设 GONE，并盯住 setVisibility 防止宿主
     * {@code showPendant()} 再置为可见。
     */
    private static boolean hookPipixiaPendant(ClassLoader cl) {
        try {
            List<Class<?>> bases = new ArrayList<>();
            for (String name : PPX_PENDANT_BASES) {
                try {
                    Class<?> base = XposedHelpers.findClass(name, cl);
                    if (base != null && !bases.contains(base)) {
                        bases.add(base);
                    }
                } catch (Throwable ignored) {
                    // 该版本没有这个基类
                }
            }
            if (bases.isEmpty()) {
                plog(TAG + "皮皮虾：未找到红包挂件基类");
                return false;
            }
            int hooked = 0;
            for (Class<?> base : bases) {
                for (Constructor<?> ctor : base.getDeclaredConstructors()) {
                    try {
                        XposedBridge.hookMethod(ctor, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                if (param.thisObject instanceof View) {
                                    ((View) param.thisObject).setVisibility(View.GONE);
                                    plog(TAG + "皮皮虾：已隐藏红包挂件 "
                                            + param.thisObject.getClass().getName());
                                }
                            }
                        });
                        hooked++;
                    } catch (Throwable ignored) {
                        // 单个构造函数挂不上不影响其它
                    }
                }
            }
            final List<Class<?>> pendantBases = bases;
            XposedHelpers.findAndHookMethod(View.class, "setVisibility", int.class, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof View)) {
                        return;
                    }
                    for (Class<?> base : pendantBases) {
                        if (base.isInstance(param.thisObject)) {
                            View view = (View) param.thisObject;
                            if (view.getVisibility() != View.GONE) {
                                view.setVisibility(View.GONE);
                            }
                            return;
                        }
                    }
                }
            });
            if (hooked > 0) {
                plog(TAG + "皮皮虾：红包挂件 hook 已挂载（基类 " + bases.size() + " 个）");
            }
            return hooked > 0;
        } catch (Throwable t) {
            plog(TAG + "皮皮虾：红包挂件 hook 失败: " + t);
            return false;
        }
    }

    private static int hookPipixia(ClassLoader cl) {
        int n = 0;
        n += b(hookPipixiaFeedAds(cl));
        n += b(hookPipixiaBottomTab(cl));
        n += b(hookPipixiaTabLabelFallback());
        n += b(hookPipixiaPendant(cl));
        n += b(hookPipixiaSplash());
        return n;
    }

    /**
     * 信息流广告：皮皮虾把广告作为 {@code AdFeedCell} 混在 {@code FeedResponse.data}
     * 里下发，直接在这个列表里过滤掉，后续 docker 自然不会创建广告卡片，也不会留空白。
     */
    private static boolean hookPipixiaFeedAds(ClassLoader cl) {
        try {
            Class<?> response = XposedHelpers.findClass(CLS_PPX_FEED_RESPONSE, cl);
            XposedHelpers.findAndHookMethod(response, "getData", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    Object result = param.getResult();
                    if (!(result instanceof List)) {
                        return;
                    }
                    try {
                        List<?> cells = (List<?>) result;
                        List<Object> ads = new ArrayList<>();
                        for (Object cell : cells) {
                            if (cell != null && cell.getClass().getName()
                                    .startsWith(PPX_AD_CELL_PREFIX)) {
                                ads.add(cell);
                            }
                        }
                        if (ads.isEmpty()) {
                            return;
                        }
                        try {
                            cells.removeAll(ads);
                        } catch (Throwable immutable) {
                            // 只读列表：返回过滤后的副本，调用方仍然拿不到广告 cell
                            List<Object> kept = new ArrayList<>(cells.size());
                            for (Object cell : cells) {
                                if (!ads.contains(cell)) {
                                    kept.add(cell);
                                }
                            }
                            param.setResult(kept);
                        }
                        plog(TAG + "皮皮虾：已过滤信息流广告 cell " + ads.size() + " 条");
                    } catch (Throwable ignored) {
                        // 单次响应过滤失败不影响其它 hook
                    }
                }
            });
            plog(TAG + "皮皮虾：信息流广告过滤已挂载");
            return true;
        } catch (Throwable t) {
            plog(TAG + "皮皮虾：信息流广告 hook 失败: " + t);
            return false;
        }
    }

    /**
     * 底部 tab：{@code MainBottomBarController.b()} 会构造
     * home / task（福利）/ message / mine 四个 entry，交给
     * {@code b.a(FragmentActivity, List)} 逐个建 tab。这里在建之前把 tag 为
     * "task" 的 entry 从列表里删掉，tab 数量直接变成 3 个。
     */
    private static boolean hookPipixiaBottomTab(ClassLoader cl) {
        try {
            Class<?> host = XposedHelpers.findClass(CLS_PPX_TAB_HOST, cl);
            Method target = null;
            for (Method m : host.getDeclaredMethods()) {
                if (!"a".equals(m.getName())) {
                    continue;
                }
                Class<?>[] types = m.getParameterTypes();
                if (types.length == 2 && types[1] == List.class) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                plog(TAG + "皮皮虾：未找到底部 tab 构建方法");
                return false;
            }
            XposedBridge.hookMethod(target, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args == null || param.args.length < 2
                            || !(param.args[1] instanceof List)) {
                        return;
                    }
                    try {
                        Context context = param.args[0] instanceof Context
                                ? (Context) param.args[0] : null;
                        List<?> tabs = (List<?>) param.args[1];
                        Iterator<?> it = tabs.iterator();
                        while (it.hasNext()) {
                            Object tab = it.next();
                            if (isWelfareTab(tab, context)) {
                                it.remove();
                                plog(TAG + "皮皮虾：已移除底部「福利」tab");
                            } else if (LOG) {
                                plog(TAG + "皮皮虾：保留 tab " + describeTab(tab, context));
                            }
                        }
                    } catch (Throwable t) {
                        plog(TAG + "皮皮虾：移除福利 tab 失败: " + t);
                    }
                }
            });

            // 频道更新时 MainBottomBarController 会调用
            // a(Context, int, TabEntry, OnClickListener) 单独替换第 1 个 tab
            // （task 福利），不拦的话福利 tab 会被重新加回来。
            for (Method m : host.getDeclaredMethods()) {
                if (!"a".equals(m.getName())) {
                    continue;
                }
                Class<?>[] types = m.getParameterTypes();
                if (types.length != 4 || types[1] != int.class) {
                    continue;
                }
                try {
                    XposedBridge.hookMethod(m, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (param.args == null || param.args.length < 3) {
                                return;
                            }
                            try {
                                Context context = param.args[0] instanceof Context
                                        ? (Context) param.args[0] : null;
                                if (isWelfareTab(param.args[2], context)) {
                                    param.setResult(null);
                                    plog(TAG + "皮皮虾：已拦截福利 tab 的动态更新");
                                }
                            } catch (Throwable ignored) {
                                // entry 结构变化时放行
                            }
                        }
                    });
                } catch (Throwable ignored) {
                    // 该重载挂不上不影响启动时的列表过滤
                }
                break;
            }
            plog(TAG + "皮皮虾：底部 tab hook 已挂载");
            return true;
        } catch (Throwable t) {
            plog(TAG + "皮皮虾：底部 tab hook 失败: " + t);
            return false;
        }
    }

    /** 判断一个 tab entry 是不是「福利」：tag=task，或标题文本是“福利”。 */
    private static boolean isWelfareTab(Object entry, Context context) {
        if (entry == null) {
            return false;
        }
        try {
            Object tag = XposedHelpers.getObjectField(entry, "a");
            if (PPX_TAB_TASK.equals(String.valueOf(tag))) {
                return true;
            }
        } catch (Throwable ignored) {
            // 字段结构变化时继续看标题
        }
        try {
            Object direct = XposedHelpers.getObjectField(entry, "c");
            if (direct instanceof String && "福利".equals(((String) direct).trim())) {
                return true;
            }
        } catch (Throwable ignored) {
            // 没有直接标题字段
        }
        try {
            Object res = XposedHelpers.getObjectField(entry, "b");
            if (context != null && res instanceof Integer && ((Integer) res) != 0
                    && "福利".equals(context.getString((Integer) res).trim())) {
                return true;
            }
        } catch (Throwable ignored) {
            // 资源 id 解析失败
        }
        return false;
    }

    /** 日志用：tag + 可读标题。 */
    private static String describeTab(Object entry, Context context) {
        String tag = "?";
        String title = "?";
        try {
            tag = String.valueOf(XposedHelpers.getObjectField(entry, "a"));
        } catch (Throwable ignored) {
            // 结构变化
        }
        try {
            Object direct = XposedHelpers.getObjectField(entry, "c");
            if (direct instanceof String && !((String) direct).isEmpty()) {
                title = (String) direct;
            } else {
                Object res = XposedHelpers.getObjectField(entry, "b");
                if (context != null && res instanceof Integer && ((Integer) res) != 0) {
                    title = context.getString((Integer) res);
                }
            }
        } catch (Throwable ignored) {
            // 结构变化
        }
        return "tag=" + tag + " title=" + title;
    }

    /**
     * 兜底：按 tab 文案“福利”直接隐藏 tab 视图。
     *
     * <p>列表过滤依赖 entry 结构，版本变化或动态注入时可能漏；这里盯住
     * {@code TextView.setText}，发现底部 TabWidget 里出现“福利”标题就把该 tab
     * GONE + 宽高压 0，并调用宿主自己的重排方法按可见 tab 数量重新分配宽度。
     */
    private static boolean hookPipixiaTabLabelFallback() {
        try {
            XposedHelpers.findAndHookMethod(TextView.class, "setText",
                    CharSequence.class, TextView.BufferType.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (!(param.thisObject instanceof TextView)
                                    || param.args[0] == null
                                    || !(param.args[0] instanceof CharSequence)) {
                                return;
                            }
                            if (!"福利".equals(param.args[0].toString().trim())) {
                                return;
                            }
                            final TextView label = (TextView) param.thisObject;
                            final Runnable hide = new Runnable() {
                                @Override
                                public void run() {
                                    hideWelfareTab(label);
                                }
                            };
                            // setText 时 tab 可能还没 add 到 TabWidget，等两拍再找
                            label.postDelayed(hide, 80);
                            label.postDelayed(hide, 500);
                        }
                    });
            return true;
        } catch (Throwable t) {
            plog(TAG + "皮皮虾：福利 tab 文案兜底 hook 失败: " + t);
            return false;
        }
    }

    private static void hideWelfareTab(TextView label) {
        try {
            final View tab = findTabRoot(label);
            if (tab == null || tab.getVisibility() == View.GONE) {
                return;
            }
            tab.setVisibility(View.GONE);
            ViewGroup.LayoutParams lp = tab.getLayoutParams();
            if (lp != null) {
                lp.width = 0;
                lp.height = 0;
                tab.setLayoutParams(lp);
            }
            // 调用 BaseTabEntry.f()，按当前可见 tab 数量重新分配宽度
            try {
                Class<?> host = Class.forName(CLS_PPX_TAB_HOST, false,
                        label.getContext().getClassLoader());
                Object instance = host.getDeclaredMethod("a").invoke(null);
                Method relayout = host.getDeclaredMethod("f");
                relayout.setAccessible(true);
                relayout.invoke(instance);
            } catch (Throwable ignored) {
                // 重排失败只影响宽度，tab 已经隐藏
            }
            plog(TAG + "皮皮虾：已按文案隐藏「福利」tab");
        } catch (Throwable t) {
            plog(TAG + "皮皮虾：隐藏福利 tab 失败: " + t);
        }
    }

    /** 从 tab 标题 TextView 往上找到 TabWidget 的直接子 View。 */
    private static View findTabRoot(View view) {
        View current = view;
        for (int depth = 0; depth < 6 && current != null; depth++) {
            ViewParent parent = current.getParent();
            if (!(parent instanceof View)) {
                return null;
            }
            View parentView = (View) parent;
            if (parentView.getClass().getName().contains("TabWidget")
                    || parentView.getId() == android.R.id.tabs) {
                return current;
            }
            current = parentView;
        }
        return null;
    }

    /** 开屏广告页：MainActivity 在下面，直接 finish 即可。 */
    private static boolean hookPipixiaSplash() {
        try {
            XposedHelpers.findAndHookMethod(Activity.class, "onCreate", Bundle.class, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof Activity)) {
                        return;
                    }
                    Activity activity = (Activity) param.thisObject;
                    if (!CLS_PPX_SPLASH_ACTIVITY.equals(activity.getClass().getName())) {
                        return;
                    }
                    try {
                        activity.getWindow().addFlags(
                                android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
                    } catch (Throwable ignored) {
                        // 窗口还没 attach 时忽略
                    }
                    try {
                        activity.finish();
                        activity.overridePendingTransition(0, 0);
                        plog(TAG + "皮皮虾：已跳过开屏广告页");
                    } catch (Throwable t) {
                        plog(TAG + "皮皮虾：结束开屏广告页失败: " + t);
                    }
                }
            });
            return true;
        } catch (Throwable t) {
            plog(TAG + "皮皮虾：开屏 hook 失败: " + t);
            return false;
        }
    }

    /* ==================== 通用工具 ==================== */

    /** PrivilegeManager 上的全部 hook，返回成功条数。 */
    private static int hookPrivilege(Class<?> c) {
        int n = 0;

        // 会员身份
        n += b(hook(c, "isVip", Boolean.TRUE));
        n += b(hook(c, "isAnyVip", Boolean.TRUE));
        n += b(hook(c, "adVipAvailable", Boolean.TRUE));

        // 广告权益（全场景 / 短剧 / 阅读消耗 / 永久）
        n += b(hook(c, "hasNoAdPrivilege", Boolean.TRUE));
        n += b(hook(c, "hasNoAdFollAllScene", Boolean.TRUE));
        n += b(hook(c, "hasNoAdForShortSeries", Boolean.TRUE));
        n += b(hook(c, "hasNoAdReadConsumptionPrivilege", Boolean.TRUE));
        n += b(hook(c, "isForeverNoAd", Boolean.TRUE));

        // 按 key 查询的通用通道，一律放行
        n += b(hook(c, "hasPrivilege", Boolean.TRUE, String.class));
        n += b(hook(c, "isNoAd", Boolean.TRUE, String.class));
        n += b(hook(c, "isBookAdFree", Integer.valueOf(1), String.class));

        // 内容权益
        n += b(hook(c, "hasReadPaidBookPrivilege", Boolean.TRUE));
        n += b(hook(c, "hasVipShortSeriesPrivilege", Boolean.TRUE));
        n += b(hook(c, "canReadShortStory", Boolean.TRUE));

        // 付费引导与评论限制
        n += b(hook(c, "showPayVipEntranceInChapterEnd", Boolean.FALSE));
        n += b(hook(c, "checkCommentForbidden", Boolean.FALSE));

        return n;
    }

    /**
     * 用固定返回值替换方法体。
     *
     * @param clazz      目标类
     * @param method     方法名
     * @param result     固定返回值，类型需与原方法返回类型一致
     * @param paramTypes 方法参数类型（无参则省略）
     * @return 是否挂载成功
     */
    private static boolean hook(Class<?> clazz, String method, Object result, Class<?>... paramTypes) {
        Object[] args = new Object[paramTypes.length + 1];
        for (int i = 0; i < paramTypes.length; i++) {
            args[i] = paramTypes[i];
        }
        args[paramTypes.length] = XC_MethodReplacement.returnConstant(result);
        try {
            XposedHelpers.findAndHookMethod(clazz, method, args);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static int b(boolean value) {
        return value ? 1 : 0;
    }
}
