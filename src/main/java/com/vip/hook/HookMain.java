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
import android.view.Window;
import android.view.WindowManager;
import android.widget.TextView;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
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
    private static final String PKG_CAINIAO = "com.cainiao.wireless";

    private static final String[] TARGET_PACKAGES = {
            PKG_FANQIE,
            PKG_HONGGUO,
            PKG_COOLAPK,
            PKG_CAINIAO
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

    /**
     * 「这条 item 是本模块藏起来的」标记。
     *
     * <p>绑定前复位必须只还原自己藏过的视图：菜鸟的列表里有大量本来就该 GONE 的
     * 子项（分隔条、占位、空态），无条件置 VISIBLE 会把它们翻出来。
     */
    private static final int TAG_AD_HIDDEN = 0x7669706a;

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
            sCoolapkMode = true;
            hooked += hookCoolapkAds();
            plog(TAG + pkg + " 已加载，广告相关 hook 数=" + hooked);
            return;
        }

        if (PKG_CAINIAO.equals(pkg)) {
            sCainiaoMode = true;
            hooked += hookCainiaoAds(cl);
            plog(TAG + pkg + " 已加载，广告相关 hook 数=" + hooked);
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

        if (PKG_HONGGUO.equals(pkg)) {
            hooked += hookHongguoLive(cl);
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

    /* ==================== 红果：直播屏蔽 ==================== */

    /** 直播落地页：全 App 唯一的原生直播间。 */
    private static final String CLS_LIVE_LITE_ACTIVITY =
            "com.dragon.read.component.biz.impl.live.ui.LiveLiteActivity";

    /** 直播页的静态启动入口：a(Context,long,Bundle) / b(Context,String)。 */
    private static final String CLS_LIVE_LITE_ENTRY =
            "com.dragon.read.component.biz.impl.live.ui.LiveLiteActivity$a";

    /** 直播/电商中枢：schema 与 roomId 两个入口都收敛到这里（未混淆）。 */
    private static final String CLS_NS_LIVE_EC_IMPL =
            "com.dragon.read.component.biz.impl.NsLiveECImpl";

    /** 直播广告实现：信息流直播卡片、预拉流都从这里走。 */
    private static final String CLS_LIVE_AD_IMPL =
            "com.dragon.read.ad.tomato.common.impl.LiveAdImpl";

    /** 首页/商城/搜索里的直播卡片 Holder。 */
    private static final String[] LIVE_FEED_HOLDERS = {
            "com.dragon.read.component.biz.impl.ui.bookmall.LiveRoomListHolder",
            "com.dragon.read.component.biz.impl.ui.bookmall.LiveAvatarListHolder",
            "com.dragon.read.component.biz.impl.ui.bookmall.BookEcomLiveAreaCardHolder",
            "com.dragon.read.component.biz.impl.ui.bookmall.BooksLiveHolder",
            "com.dragon.read.component.biz.impl.ui.bookmall.EComLiveHolder",
            "com.dragon.read.component.biz.impl.ui.bookmall.EComLiveHolderV2",
            "com.dragon.read.component.biz.impl.ui.bookmall.EComSearchLiveHolder"
    };

    /** 章末「更多」里的直播卡片（直接是一个 View，不是 ViewHolder）。 */
    private static final String[] LIVE_CARD_VIEWS = {
            "com.dragon.read.ad.chapterend.morecardview.ChapterEndLiveCardItemView"
    };

    private static int sLiveLogCount = 0;

    private static void liveLog(String msg) {
        synchronized (HookMain.class) {
            if (sLiveLogCount > 40) {
                return;
            }
            sLiveLogCount++;
        }
        plog(TAG + "[直播] " + msg);
    }

    /**
     * 红果短剧：直播整体屏蔽。
     *
     * <p>四条链路一起断，缺一条就会「点得进去」：
     * <ol>
     *   <li>页面：{@code LiveLiteActivity} 的 onCreate/onStart/onResume 直接 finish（兜底）；</li>
     *   <li>入口：{@code LiveLiteActivity$a} 的两个静态启动方法置空；</li>
     *   <li>中枢：{@code NsLiveECImpl} 的 handleSchema / handleRoomId / enterLiveRoom
     *       / interceptHandleLiveSchema，在页面创建之前就断链；</li>
     *   <li>广告与卡片：{@code LiveAdImpl} 不预拉流、点不动，两个直播卡 Holder 一创建就隐藏。</li>
     * </ol>
     */
    private static int hookHongguoLive(ClassLoader cl) {
        int n = 0;
        n += hookLivePage(cl);
        n += hookLiveEntry(cl);
        n += hookLiveCenter(cl);
        n += hookLiveAd(cl);
        n += hookLiveFeedHolders(cl);
        n += hookLiveCardViews(cl);
        if (hookLiveLabelHiding()) {
            n++;
        }
        if (hookLiveTagViews()) {
            n++;
        }
        hookLiveAdapterReset(cl);
        liveLog("直播 hook 组数=" + n);
        return n;
    }

    /** 兜底：直播页一出现就结束，避免插件/版本变化绕过其它入口拦截。 */
    private static int hookLivePage(ClassLoader cl) {
        Class<?> page;
        try {
            page = XposedHelpers.findClass(CLS_LIVE_LITE_ACTIVITY, cl);
        } catch (Throwable t) {
            return 0;
        }
        XC_MethodHook kill = new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                try {
                    Activity activity = (Activity) param.thisObject;
                    if (!activity.isFinishing()) {
                        liveLog("结束直播页: " + activity.getClass().getName());
                        activity.finish();
                    }
                } catch (Throwable ignored) {
                    // 页面已经销毁
                }
            }
        };
        int n = 0;
        try {
            XposedHelpers.findAndHookMethod(page, "onCreate", Bundle.class, kill);
            n++;
        } catch (Throwable ignored) {
            // 该方法不存在
        }
        for (String method : new String[]{"onStart", "onResume"}) {
            try {
                XposedHelpers.findAndHookMethod(page, method, kill);
                n++;
            } catch (Throwable ignored) {
                // 该方法不存在
            }
        }
        return n > 0 ? 1 : 0;
    }

    /** 直播页的两个静态启动入口，是「点卡片/点入口」最直接的落点。 */
    private static int hookLiveEntry(ClassLoader cl) {
        Class<?> entry;
        try {
            entry = XposedHelpers.findClass(CLS_LIVE_LITE_ENTRY, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        if (hookByName(entry, "a", 3, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                liveLog("拦下直播间启动 LiveLiteActivity$a.a");
                param.setResult(null);
            }
        }, "直播入口 a")) {
            n++;
        }
        if (hookByName(entry, "b", 2, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                liveLog("拦下直播 schema 启动 LiveLiteActivity$a.b");
                param.setResult(false);
            }
        }, "直播入口 b")) {
            n++;
        }
        return n > 0 ? 1 : 0;
    }

    /** 中枢类：schema / roomId / 直接进场 都在页面创建前返回，调用方拿不到可用的跳转结果。 */
    private static int hookLiveCenter(ClassLoader cl) {
        Class<?> center;
        try {
            center = XposedHelpers.findClass(CLS_NS_LIVE_EC_IMPL, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        XC_MethodHook reject = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                liveLog("拦下直播入口: " + param.method.getName());
                param.setResult(false);
            }
        };
        XC_MethodHook swallow = new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                liveLog("吞掉直播调用: " + param.method.getName());
                param.setResult(null);
            }
        };
        if (hookByName(center, "handleSchema", 2, reject, "handleSchema")) {
            n++;
        }
        if (hookByName(center, "handleRoomId", 3, reject, "handleRoomId")) {
            n++;
        }
        if (hookByName(center, "interceptHandleLiveSchema", 3, swallow, "interceptHandleLiveSchema")) {
            n++;
        }
        if (hookByName(center, "enterLiveRoom", 3, swallow, "enterLiveRoom")) {
            n++;
        }
        return n > 0 ? 1 : 0;
    }

    /** 直播广告：信息流里的直播推广不再预拉流，点击也不进场。 */
    private static int hookLiveAd(ClassLoader cl) {
        Class<?> ad;
        try {
            ad = XposedHelpers.findClass(CLS_LIVE_AD_IMPL, cl);
        } catch (Throwable t) {
            return 0;
        }
        int n = 0;
        if (hookByName(ad, "openNonAdLive", 4, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                liveLog("拦下直播广告 openNonAdLive");
                param.setResult(false);
            }
        }, "openNonAdLive")) {
            n++;
        }
        if (hookByName(ad, "enterLiveRoom", 2, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                liveLog("拦下直播广告 enterLiveRoom");
                param.setResult(null);
            }
        }, "LiveAdImpl.enterLiveRoom")) {
            n++;
        }
        if (hookByName(ad, "enablePrePullStream", 0, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                param.setResult(false);
            }
        }, "enablePrePullStream")) {
            n++;
        }
        return n > 0 ? 1 : 0;
    }

    /** 直播卡片：ViewHolder 一创建就把 itemView 藏掉，首页/商城不再出现直播预览。 */
    private static int hookLiveFeedHolders(ClassLoader cl) {
        int n = 0;
        for (String name : LIVE_FEED_HOLDERS) {
            Class<?> holder;
            try {
                holder = XposedHelpers.findClass(name, cl);
            } catch (Throwable ignored) {
                continue;
            }
            XC_MethodHook hide = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    hideLiveHolder(param.thisObject);
                }
            };
            for (Constructor<?> ctor : holder.getDeclaredConstructors()) {
                if (hookMemberCompat(ctor, hide, "直播卡片构造")) {
                    n++;
                }
            }
            // 复用时再压一次，避免 adapter 重新 bind 时把可见性改回来
            try {
                XposedHelpers.findAndHookMethod(holder, "onBind", Object.class, int.class, hide);
                n++;
            } catch (Throwable ignored) {
                // 该版本没有 onBind 覆写
            }
        }
        return n > 0 ? 1 : 0;
    }

    /** 章末直播卡：直接构造 View 的入口，构造完就隐藏。 */
    private static int hookLiveCardViews(ClassLoader cl) {
        int n = 0;
        for (String name : LIVE_CARD_VIEWS) {
            Class<?> clazz;
            try {
                clazz = XposedHelpers.findClass(name, cl);
            } catch (Throwable ignored) {
                continue;
            }
            for (Constructor<?> ctor : clazz.getDeclaredConstructors()) {
                if (hookMemberCompat(ctor, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        if (param.thisObject instanceof View) {
                            View view = (View) param.thisObject;
                            view.setVisibility(View.GONE);
                            ViewGroup.LayoutParams lp = view.getLayoutParams();
                            if (lp != null) {
                                lp.height = 0;
                                view.setLayoutParams(lp);
                            }
                            liveLog("隐藏章末直播卡: " + view.getClass().getName());
                        }
                    }
                }, "章末直播卡构造")) {
                    n++;
                }
            }
        }
        return n > 0 ? 1 : 0;
    }

    /**
     * 直播预览卡兜底：推荐流里的直播卡是「原生 item + 文字角标」，不一定走前面那些
     * Holder 类（实测 7.4.7.32 的卡片就有自己的宿主）。这里按文案定位：
     * 「直播中」「点击进入直播间」出现时，把它所在的列表 item 整条隐藏。
     */
    private static boolean hookLiveLabelHiding() {
        try {
            XposedHelpers.findAndHookMethod(TextView.class, "setText",
                    CharSequence.class, TextView.BufferType.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            if (!(param.thisObject instanceof TextView)
                                    || !(param.args[0] instanceof CharSequence)) {
                                return;
                            }
                            String text = param.args[0].toString().trim();
                            if (!"直播中".equals(text) && !text.contains("点击进入直播间")) {
                                return;
                            }
                            liveLog("命中直播卡文案: " + text);
                            if (hideCardOf((TextView) param.thisObject)) {
                                liveLog("已隐藏直播卡片: " + text);
                            } else {
                                liveLog("直播卡定位失败，未能隐藏: " + text);
                            }
                        }
                    });
            return true;
        } catch (Throwable t) {
            plog(TAG + "[直播] 直播卡片文案 hook 失败: " + t);
            return false;
        }
    }

    /** 「直播中」「点击进入直播间」两个文案控件的资源 id，首次使用时解析并缓存。 */
    private static volatile int sLiveTagId = -1;
    private static volatile int sLiveEnterId = -1;

    private static int resolveId(View view, String name) {
        try {
            return view.getContext().getResources().getIdentifier(name, "id", PKG_HONGGUO);
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * 按控件 id 兜底。
     *
     * <p>文案 hook 只能覆盖「运行时 setText」的路径；如果角标是布局里写死的
     * {@code android:text}，绑定阶段就不会再调 setText。这里直接盯控件挂上窗口的时刻，
     * 命中「直播中」/「点击进入直播间」这两个 id 就把整条 item 隐藏。
     */
    private static boolean hookLiveTagViews() {
        try {
            XposedHelpers.findAndHookMethod(View.class, "onAttachedToWindow", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!(param.thisObject instanceof View)) {
                        return;
                    }
                    View view = (View) param.thisObject;
                    int tagId = sLiveTagId;
                    int enterId = sLiveEnterId;
                    if (tagId == -1 || enterId == -1) {
                        tagId = resolveId(view, "iw2");
                        enterId = resolveId(view, "jqu");
                        sLiveTagId = tagId;
                        sLiveEnterId = enterId;
                    }
                    int id = view.getId();
                    if (id == 0 || (id != tagId && id != enterId)) {
                        return;
                    }
                    if (hideCardOf(view)) {
                        liveLog("已隐藏直播卡片(按 id): " + (id == tagId ? "直播中" : "点击进入直播间"));
                    }
                }
            });
            return true;
        } catch (Throwable t) {
            plog(TAG + "[直播] 直播角标 id hook 失败: " + t);
            return false;
        }
    }

    /** 红果不是加固包，适配器基类可以直接拿到；复用酷安的「绑定前复位」逻辑。 */
    private static void hookLiveAdapterReset(ClassLoader cl) {
        try {
            Class<?> adapter = XposedHelpers.findClass(
                    "androidx.recyclerview.widget.RecyclerView$Adapter", cl);
            hookAdapterClass(adapter);
        } catch (Throwable t) {
            plog(TAG + "[直播] 列表复位 hook 失败: " + t);
        }
    }

    /** 把直播 Holder 的 itemView 藏掉并压成 0 高，列表里不留空白占位。 */
    private static void hideLiveHolder(Object holder) {
        try {
            Object itemView = XposedHelpers.getObjectField(holder, "itemView");
            if (!(itemView instanceof View)) {
                return;
            }
            View view = (View) itemView;
            view.setVisibility(View.GONE);
            ViewGroup.LayoutParams lp = view.getLayoutParams();
            if (lp != null && lp.height != 0) {
                lp.height = 0;
                view.setLayoutParams(lp);
            }
            liveLog("隐藏直播卡片: " + view.getClass().getName());
        } catch (Throwable ignored) {
            // itemView 还没初始化
        }
    }

    /** 按「方法名 + 参数个数」找方法再挂，避开混淆过的参数类型。 */
    private static boolean hookByName(Class<?> clazz, String name, int paramCount,
                                      XC_MethodHook callback, String label) {
        boolean hooked = false;
        for (Method m : clazz.getDeclaredMethods()) {
            if (!m.getName().equals(name) || m.getParameterTypes().length != paramCount) {
                continue;
            }
            if (hookMemberCompat(m, callback, label)) {
                hooked = true;
            }
        }
        return hooked;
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
                    if (!sCoolapkMode) {
                        return;
                    }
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
                    scheduleSplashDiag(activity);
                    probeSplashClasses(activity);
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
                    if (!(param.thisObject instanceof Activity)) {
                        return;
                    }
                    Activity activity = (Activity) param.thisObject;
                    if (sCoolapkMode) {
                        scheduleSplashDiag(activity);
                    }
                    if (isAdActivity(activity)) {
                        killAdActivity(activity, false);
                    }
                }
            });
            // 广告容器可能被 App 重新置为可见，这里盯住 setVisibility（只对酷安的内嵌开屏有意义）
            if (sCoolapkMode) {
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
            }
            return true;
        } catch (Throwable t) {
            plog(TAG + "广告页 hook 失败: " + t);
            return false;
        }
    }

    /** 是否开屏/插屏广告页；用包名前缀覆盖后续版本新增的开屏 Activity。 */
    private static boolean isAdActivity(Activity activity) {
        String name = activity.getClass().getName();
        for (String ad : CAINIAO_AD_ACTIVITIES) {
            if (ad.equals(name)) {
                return true;
            }
        }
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

    /**
     * 兼容性 hook。
     *
     * <p>酷安的易盾壳会在 App 进程里塞一个阉割版
     * {@code de.robv.android.xposed.XposedBridge}（只剩 {@code log}，没有 {@code hookMethod}），
     * 直接调用会抛 {@code NoSuchMethodError}，而且是在钩子安装阶段静默失效——
     * 表现就是「开屏容器藏得住、Fragment 的生命周期钩子却一个都没装上」。
     * 这里统一改走 {@code XposedHelpers.findAndHookMethod/Constructor}，
     * 框架侧那条路不经过壳里的假类。
     */
    private static boolean hookMemberCompat(Member member, XC_MethodHook callback, String label) {
        if (member == null) {
            return false;
        }
        try {
            Class<?> clazz = member.getDeclaringClass();
            Class<?>[] types;
            Object[] args;
            if (member instanceof Method) {
                types = ((Method) member).getParameterTypes();
                args = new Object[types.length + 1];
                System.arraycopy(types, 0, args, 0, types.length);
                args[types.length] = callback;
                XposedHelpers.findAndHookMethod(clazz, member.getName(), args);
            } else if (member instanceof Constructor) {
                types = ((Constructor<?>) member).getParameterTypes();
                args = new Object[types.length + 1];
                System.arraycopy(types, 0, args, 0, types.length);
                args[types.length] = callback;
                XposedHelpers.findAndHookConstructor(clazz, args);
            } else {
                XposedBridge.hookMethod(member, callback);
            }
            return true;
        } catch (Throwable t) {
            plog(TAG + "hook 失败(" + label + "): " + t);
            return false;
        }
    }

    /* -------- 开屏诊断（仅 LOG 构建，release 版里是死代码） -------- */

    /**
     * 每个 Activity 只抓一轮现场。
     *
     * <p>开屏问题都是「看不见但挡着」这类视觉/触摸错位，靠猜没用：这里在 Activity
     * 出现后的 0.3s / 1.2s / 2.6s 把窗口标志和整棵 decor 视图树打进日志，
     * 一眼就能看出是哪个 View 盖住了屏幕、状态栏是谁藏的。
     */
    private static final Set<String> DIAG_DONE = Collections.synchronizedSet(new HashSet<String>());

    private static void scheduleSplashDiag(final Activity activity) {
        if (!LOG || activity == null) {
            return;
        }
        final String key = activity.getClass().getName() + "@"
                + Integer.toHexString(System.identityHashCode(activity));
        if (!DIAG_DONE.add(key)) {
            return;
        }
        final long[] delays = {300L, 1200L, 2600L};
        for (final long delay : delays) {
            try {
                activity.getWindow().getDecorView().postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        dumpSplashDiag(activity, delay);
                    }
                }, delay);
            } catch (Throwable ignored) {
                // 窗口还没建立就放弃这一轮
            }
        }
    }

    private static void dumpSplashDiag(Activity activity, long atMs) {
        try {
            Window window = activity.getWindow();
            View decor = window == null ? null : window.getDecorView();
            WindowManager.LayoutParams attrs = window == null ? null : window.getAttributes();
            int flags = attrs == null ? 0 : attrs.flags;
            StringBuilder head = new StringBuilder();
            head.append("[diag+").append(atMs).append("ms] ")
                    .append(activity.getClass().getName())
                    .append(" finishing=").append(activity.isFinishing())
                    .append(" flags=0x").append(Integer.toHexString(flags));
            if ((flags & WindowManager.LayoutParams.FLAG_FULLSCREEN) != 0) {
                head.append("(FLAG_FULLSCREEN)");
            }
            if ((flags & WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0) {
                head.append("(NOT_TOUCHABLE)");
            }
            head.append(" sysUi=0x")
                    .append(decor == null ? "?" : Integer.toHexString(decor.getSystemUiVisibility()))
                    .append(" intent=").append(describeIntent(activity.getIntent()));
            plog(TAG + head);
            if (decor != null) {
                StringBuilder tree = new StringBuilder();
                dumpViewTree(tree, decor, 0, new int[]{0});
                plog(TAG + "[diag] decor 视图树:\n" + tree);
            }
        } catch (Throwable t) {
            plog(TAG + "[diag] 抓现场失败: " + t);
        }
    }

    /** 递归打出视图树：类名#id 可见性 alpha 尺寸，命中广告视图的关键信息都在这一行里。 */
    private static void dumpViewTree(StringBuilder sb, View view, int depth, int[] budget) {
        if (view == null || depth > 16 || budget[0] >= 160) {
            return;
        }
        budget[0]++;
        for (int i = 0; i < depth; i++) {
            sb.append("  ");
        }
        sb.append(view.getClass().getName());
        int id = view.getId();
        if (id != View.NO_ID) {
            String name = resName(view, id);
            if (name != null) {
                sb.append('#').append(name);
            }
        }
        sb.append(" vis=").append(visibilityName(view.getVisibility()))
                .append(" a=").append(String.format(Locale.US, "%.2f", view.getAlpha()))
                .append(' ').append(view.getWidth()).append('x').append(view.getHeight());
        if (view.isClickable()) {
            sb.append(" clickable");
        }
        if (!view.isAttachedToWindow()) {
            sb.append(" detached");
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            if (group.getChildCount() > 0) {
                sb.append(" children=").append(group.getChildCount());
            }
        }
        sb.append('\n');
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                dumpViewTree(sb, group.getChildAt(i), depth + 1, budget);
            }
        }
    }

    private static String visibilityName(int visibility) {
        switch (visibility) {
            case View.VISIBLE:
                return "V";
            case View.INVISIBLE:
                return "I";
            case View.GONE:
                return "G";
            default:
                return String.valueOf(visibility);
        }
    }

    private static String resName(View view, int id) {
        synchronized (ID_NAMES) {
            if (ID_NAMES.containsKey(id)) {
                String cached = ID_NAMES.get(id);
                return cached == null || cached.isEmpty() ? null : cached;
            }
        }
        String name = null;
        try {
            name = view.getResources().getResourceEntryName(id);
        } catch (Throwable ignored) {
            // 非本包资源
        }
        synchronized (ID_NAMES) {
            ID_NAMES.put(id, name == null ? "" : name);
        }
        return name;
    }

    private static String describeIntent(Intent intent) {
        if (intent == null) {
            return "null";
        }
        return intent.getComponent() != null
                ? intent.getComponent().flattenToShortString()
                : String.valueOf(intent.getAction());
    }

    /* -------- 内嵌开屏 SplashAdFragment -------- */

    /** 已经主动解析过开屏类，避免每次 Activity 生命周期都去 findClass。 */
    private static volatile boolean sSplashClassesProbed = false;

    /**
     * 主动解析并接管开屏相关类。
     *
     * <p>踩过的坑：易盾壳里的类由 ART 直接解析，`ClassLoader.loadClass` 钩子只能看到
     * `Class.forName` 这一类调用，静态引用的 `SplashAdFragment` 根本不会经过它，
     * 结果是「开屏容器被隐藏了，但 Fragment 的生命周期钩子从没装上，SDK 的手势一直活着」。
     * 这里在 Activity 起来后用 findClass 主动触发加载，把钩子补上。
     */
    private static void probeSplashClasses(Activity activity) {
        if (sSplashClassesProbed || activity == null) {
            return;
        }
        ClassLoader cl = activity.getClassLoader();
        if (cl == null) {
            return;
        }
        sSplashClassesProbed = true;
        try {
            Class<?> fragment = XposedHelpers.findClass(CLS_SPLASH_AD_FRAGMENT, cl);
            hookSplashFragment(fragment);
            plog(TAG + "已主动接管开屏 Fragment 类: " + fragment.getName());
        } catch (Throwable t) {
            plog(TAG + "开屏 Fragment 类解析失败: " + t);
            sSplashClassesProbed = false;
        }
        try {
            Class<?> splashView = XposedHelpers.findClass(
                    "com.coolapk.market.view.splash.CoolapkSplashView", cl);
            hookCoolapkSplashView(splashView);
        } catch (Throwable ignored) {
            // 该版本没有这个类
        }
    }

    /** 开屏主视图（CoolapkSplashView）：一创建就退出可见性，避免它的点击/摇一摇层存活。 */
    private static boolean hookCoolapkSplashView(Class<?> clazz) {
        if (!sHookedSplashView) {
            synchronized (HookMain.class) {
                if (sHookedSplashView) {
                    return true;
                }
                try {
                    // stub 里没有 hookAllConstructors，直接遍历构造器逐个挂
                    for (java.lang.reflect.Constructor<?> ctor : clazz.getDeclaredConstructors()) {
                        hookMemberCompat(ctor, new XC_MethodHook() {
                            @Override
                            protected void afterHookedMethod(MethodHookParam param) {
                                if (param.thisObject instanceof View) {
                                    View view = (View) param.thisObject;
                                    view.setVisibility(View.GONE);
                                    view.setClickable(false);
                                    plog(TAG + "开屏主视图已隐藏: " + view.getClass().getName());
                                }
                            }
                        }, "开屏主视图构造");
                    }
                    sHookedSplashView = true;
                    return true;
                } catch (Throwable t) {
                    plog(TAG + "开屏主视图 hook 失败: " + t);
                    return false;
                }
            }
        }
        return true;
    }

    private static volatile boolean sHookedSplashView = false;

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
        final String lifecycleTag = lifecycleName;
        boolean hookedOk = hookMemberCompat(lifecycle, new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                Object fragment = param.thisObject;
                if (fragment == null || fragment.getClass() != fragmentClass) {
                    return;
                }
                logSplashFragmentState(fragment, lifecycleTag);
                dismissSplashFragment(fragment);
            }
        }, "开屏 Fragment 生命周期");
        if (!hookedOk) {
            return false;
        }
        plog(TAG + "内嵌开屏已接管: " + fragmentClass.getName() + "#" + lifecycleName);
        return true;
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

    /** 记录开屏 Fragment 的视图状态：尺寸/可见性/父容器，用来判断「藏没藏住、挂在哪一层」。 */
    private static void logSplashFragmentState(Object fragment, String lifecycleName) {
        if (!LOG) {
            return;
        }
        try {
            Object view = fragment.getClass().getMethod("getView").invoke(fragment);
            if (!(view instanceof View)) {
                plog(TAG + "开屏 Fragment#" + lifecycleName + " 无视图");
                return;
            }
            View v = (View) view;
            plog(TAG + "开屏 Fragment#" + lifecycleName
                    + " view=" + v.getClass().getName()
                    + " vis=" + visibilityName(v.getVisibility())
                    + " a=" + String.format(Locale.US, "%.2f", v.getAlpha())
                    + " " + v.getWidth() + "x" + v.getHeight()
                    + " parent=" + (v.getParent() == null
                    ? "null" : v.getParent().getClass().getName()));
        } catch (Throwable t) {
            plog(TAG + "开屏 Fragment#" + lifecycleName + " 读视图失败: " + t);
        }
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
            item.setTag(TAG_AD_HIDDEN, Boolean.TRUE);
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
                            if (LOG && name.startsWith("com.coolapk.market.view.splash.")) {
                                plog(TAG + "加载开屏相关类: " + name);
                            }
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
                hookMemberCompat(target, new XC_MethodHook() {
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
                            if (sCainiaoMode) {
                                maybeHideCainiaoIconScroller(view, holder);
                                maybeHideCainiaoFeedView(view);
                            }
                            // 上一轮被压成 0 高的卡片，复用时要还原原始高度，否则会留下空白行
                            Object original = view.getTag(TAG_ORIG_H);
                            if (original instanceof Integer) {
                                ViewGroup.LayoutParams lp = view.getLayoutParams();
                                if (lp != null && lp.height != (Integer) original) {
                                    lp.height = (Integer) original;
                                    view.setLayoutParams(lp);
                                }
                                view.setTag(TAG_ORIG_H, null);
                            }
                            // 只还原「本模块藏起来」的 item：列表里本来就该 GONE 的子项
                            // 被无条件置 VISIBLE 会变成不该出现的内容
                            if (view.getTag(TAG_AD_HIDDEN) != null) {
                                view.setTag(TAG_AD_HIDDEN, null);
                                if (view.getVisibility() != View.VISIBLE) {
                                    view.setVisibility(View.VISIBLE);
                                }
                            }
                        } catch (Throwable ignored) {
                            // 单个 holder 复位失败不影响绑定
                        }
                    }
                }, "RecyclerView.Adapter#bindViewHolder");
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
                hookMemberCompat(ctor, new XC_MethodHook() {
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
                }, "广告控件构造");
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
                hookMemberCompat(m, new XC_MethodHook() {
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
                }, "广告判定方法观察");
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

    /* ==================== 菜鸟 ==================== */

    /**
     * 开屏广告的总闸。
     *
     * <p>{@code requestMamaAndRtbSplash(boolean)} 被 {@code WelcomeActivity} 用来决定
     * 「这次启动要不要拉开屏广告」：返回 true 才会依次去请求 RTB / 阿里妈妈 / 穿山甲竞价，
     * 返回 false 就是「本次不展示广告」，调用方直接跳 {@code guoguo://go/home_page}。
     * 也就是说这一处让掉，三家 SDK 的请求根本不会发出去，而不是拉回来再藏起来——
     * 既没有广告，也没有白屏等待（它的超时是 1s 起）。
     */
    private static final String CLS_CAINIAO_WELCOME =
            "com.cainiao.wireless.homepage.view.activity.WelcomeActivity";

    /** 广告专用 Activity：进去除了看广告没有别的功能，直接结束。 */
    private static final String[] CAINIAO_AD_ACTIVITIES = {
            "com.cainiao.wireless.homepage.view.activity.AdsActivity",
            "com.cainiao.wireless.homepage.splash.preview.SplashAdsPreviewDownloadActivity"
    };

    /**
     * 信息流适配器：首页「为你推荐」用 RecommendAdapter，详情页底部推荐用 UGCRecommendAdapter。
     * 两者共用同一套数据结构和同一个数据入口 {@code setDataChange}，只是类不同。
     */
    private static final String[] CAINIAO_FEED_ADAPTERS = {
            "com.cainiao.wireless.recommend.RecommendAdapter",
            "com.cainiao.wireless.footer.adapter.sub.UGCRecommendAdapter"
    };

    /**
     * 三方广告 SDK 渲染位的 templateCode。
     *
     * <p>菜鸟的推荐流是「自家商品位 + 三方广告位」混排：商品位不带 templateCode（缺省时
     * 代码自己补一个 {@code fly_ad_goods}），三方 SDK 位则明确带这几个值。所以按这个集合
     * 判定既不会误伤商品卡片，也不会漏掉穿山甲/优量汇插进来的广告卡。
     */
    private static final String[] CAINIAO_SDK_AD_TEMPLATES = {
            "feeds_sdk_server_bidding_ad",
            "fly_ad_third_party_live",
            "fly_ad_third_party_picture",
            "fly_ad_third_party_video",
            "fly_ad_third_party_ylh_picture",
            "fly_ad_third_party_ylh_video"
    };

    /** 站内广告位（adx）的投放来源码：21 = 优量汇，22 = 穿山甲；商品位没有这个字段。 */
    private static final String[] CAINIAO_SDK_AD_SOURCES = {"21", "22"};

    /** 当前进程是不是酷安：开屏容器 id、诊断这些只对酷安有意义。 */
    private static volatile boolean sCoolapkMode = false;

    /** 当前进程是不是菜鸟：诊断日志按 App 分流。 */
    private static volatile boolean sCainiaoMode = false;

    private static int hookCainiaoAds(ClassLoader cl) {
        int n = 0;
        n += b(hookCainiaoSplash(cl));
        n += b(hookAdActivities());
        n += b(hookCainiaoFeedAds(cl));
        n += b(hookCainiaoFloatAds(cl));
        n += hookCainiaoUiCleanup(cl);
        // 角标兜底：自售广告位、SDK 自己画的「广告」角标都靠这一层收尾
        n += b(hookAdLabelHiding());
        return n;
    }

    /** 开屏：让「要不要拉开屏广告」永远回答「不拉」。 */
    private static boolean hookCainiaoSplash(ClassLoader cl) {
        Class<?> welcome = findFirstClass(cl, new String[]{CLS_CAINIAO_WELCOME});
        if (welcome == null) {
            plog(TAG + "未找到菜鸟 WelcomeActivity，跳过开屏广告拦截");
            return false;
        }
        boolean ok = hook(welcome, "requestMamaAndRtbSplash", Boolean.FALSE, boolean.class);
        plog(TAG + "菜鸟开屏广告拦截" + (ok ? "已挂载" : "挂载失败"));
        return ok;
    }

    /**
     * 信息流广告：列表绑定阶段按数据判定，命中就把整条 item 隐藏。
     *
     * <p>判定放在 {@code onBindViewHolder} 之后而不是数据入口 {@code setDataChange}：
     * 适配器内部还维护着一份与 {@code dataSource} 同步的下标表，从列表里删元素会让两边
     * 下标错位（删除、翻页定位都会跟着错）。隐藏视图则不动任何数据结构，
     * 复用时由 {@link #hookAdapterClass} 的绑定前钩子还原。
     */
    private static boolean hookCainiaoFeedAds(ClassLoader cl) {
        boolean any = false;

        // 所有 RecyclerView 子类必经的绑定入口，负责「复用前复位」
        Class<?> rvAdapter = findFirstClass(cl, new String[]{
                "android.support.v7.widget.RecyclerView$Adapter",
                "androidx.recyclerview.widget.RecyclerView$Adapter"
        });
        if (rvAdapter != null) {
            hookAdapterClass(rvAdapter);
            any = true;
        }

        for (String name : CAINIAO_FEED_ADAPTERS) {
            Class<?> adapter = findFirstClass(cl, new String[]{name});
            if (adapter == null) {
                continue;
            }
            any |= hookCainiaoFeedAdapter(adapter);
        }
        return any;
    }

    /** 给单个信息流适配器挂「绑定时判广告 + 隐藏 item」。 */
    private static boolean hookCainiaoFeedAdapter(Class<?> adapter) {
        Method target = null;
        for (Method m : adapter.getDeclaredMethods()) {
            if (!"onBindViewHolder".equals(m.getName())) {
                continue;
            }
            Class<?>[] types = m.getParameterTypes();
            if (types.length == 2 && types[1] == int.class) {
                target = m;
                break;
            }
        }
        if (target == null) {
            return false;
        }
        final boolean[] installed = {false};
        try {
            installed[0] = hookMemberCompat(target, new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        Object holder = param.args[0];
                        if (holder != null && param.args[1] instanceof Integer) {
                            int position = (Integer) param.args[1];
                            Object item = XposedHelpers.callMethod(
                                    param.thisObject, "getItemContent", position);
                            if (!isCainiaoAdItem(item)) {
                                return;
                            }
                            if (hideFeedItem(holder)) {
                                plog(TAG + "菜鸟信息流广告已隐藏: position=" + position);
                            }
                        }
                    } catch (Throwable ignored) {
                        // 单条判定失败不影响绑定
                    }
                }
            }, "菜鸟信息流绑定");
        } catch (Throwable t) {
            plog(TAG + "菜鸟信息流 hook 失败 " + adapter.getName() + ": " + t);
        }
        return installed[0];
    }

    /**
     * 这条信息流数据是不是广告。
     *
     * <p>只认三方 SDK 的两种稳定特征：templateCode 命中 SDK 模板位，或者 adItemDetail
     * 里带 SDK 投放来源（adSource 21/22）／三方 DSP 名。商品位两个都不带。
     */
    private static boolean isCainiaoAdItem(Object item) {
        if (item == null) {
            return false;
        }
        try {
            Object template = XposedHelpers.callMethod(item, "getString", "templateCode");
            if (template instanceof String) {
                for (String t : CAINIAO_SDK_AD_TEMPLATES) {
                    if (t.equals(template)) {
                        return true;
                    }
                }
            }
            Object detail = XposedHelpers.callMethod(item, "getJSONObject", "adItemDetail");
            if (detail != null) {
                Object source = XposedHelpers.callMethod(detail, "getString", "adSource");
                if (source instanceof String) {
                    for (String s : CAINIAO_SDK_AD_SOURCES) {
                        if (s.equals(source)) {
                            return true;
                        }
                    }
                }
                if (XposedHelpers.callMethod(detail, "getString", "dsp_name") != null) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // 数据结构变了就当作非广告，交给角标兜底
        }
        return false;
    }

    /** 把 holder 的 item 根视图藏掉，并把高度压成 0（复用前由绑定钩子还原）。 */
    private static boolean hideFeedItem(Object holder) {
        try {
            Object itemView = XposedHelpers.getObjectField(holder, "itemView");
            if (!(itemView instanceof View)) {
                return false;
            }
            View view = (View) itemView;
            view.setTag(TAG_ITEM_ROOT, view);
            ViewGroup.LayoutParams lp = view.getLayoutParams();
            if (lp != null) {
                if (view.getTag(TAG_ORIG_H) == null) {
                    view.setTag(TAG_ORIG_H, lp.height);
                }
                lp.height = 0;
                view.setLayoutParams(lp);
            }
            view.setVisibility(View.GONE);
            view.setTag(TAG_AD_HIDDEN, Boolean.TRUE);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * 广告红包悬浮球（「看广告领红包」那个球）。
     *
     * <p>它是 {@code AdRedPackFloatingBallView} 把 {@code cn_ad_rp_floating_ball_layout}
     * inflate 进一个自带容器、再把整个容器 addView 到 WindowManager 的。容器本身是个普通
     * FrameLayout，按类名拦不到，所以分两步：
     * <ol>
     *   <li>inflate 命中这个布局名时，给根视图打标记并藏掉——布局名是唯一稳定特征；</li>
     *   <li>贴窗口时检查容器里有没有带标记的子视图，有就不 addView，窗口根本不创建，
     *       不会留下「看不见但能挡住触摸」的空窗。</li>
     * </ol>
     */
    private static final int TAG_AD_FLOAT = 0x7669706b;

    /** 悬浮球布局名（资源 id 每次编译都会变，名字不变）。 */
    private static final String CAINIAO_FLOAT_LAYOUT = "cn_ad_rp_floating_ball";

    private static final Map<Integer, Boolean> FLOAT_LAYOUT_CACHE = new HashMap<>();

    private static boolean hookCainiaoFloatAds(ClassLoader cl) {
        Class<?> inflater = findFirstClass(cl, new String[]{"android.view.LayoutInflater"});
        Class<?> wmImpl = findFirstClass(cl, new String[]{"android.view.WindowManagerImpl"});
        if (inflater == null || wmImpl == null) {
            return false;
        }
        boolean ok = false;
        try {
            XposedHelpers.findAndHookMethod(inflater, "inflate",
                    int.class, ViewGroup.class, boolean.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object result = param.getResult();
                            if (!(result instanceof View) || !(param.args[0] instanceof Integer)) {
                                return;
                            }
                            View view = (View) result;
                            if (!isCainiaoFloatLayout(view.getContext(), (Integer) param.args[0])) {
                                return;
                            }
                            view.setTag(TAG_AD_FLOAT, Boolean.TRUE);
                            view.setVisibility(View.GONE);
                            plog(TAG + "已隐藏广告红包悬浮球");
                        }
                    });
            ok = true;
        } catch (Throwable t) {
            plog(TAG + "悬浮球 inflate 拦截失败: " + t);
        }
        try {
            XposedHelpers.findAndHookMethod(wmImpl, "addView",
                    View.class, ViewGroup.LayoutParams.class, new XC_MethodHook() {
                        @Override
                        protected void beforeHookedMethod(MethodHookParam param) {
                            if (containsAdFloat(param.args[0])) {
                                param.setResult(null);
                                plog(TAG + "已拦截广告悬浮窗");
                            }
                        }
                    });
            ok = true;
        } catch (Throwable t) {
            plog(TAG + "悬浮窗拦截失败: " + t);
        }
        return ok;
    }

    /** 布局名判定，按资源 id 缓存——inflate 是每帧都有可能走的热路径，不能每次都查名字。 */
    private static boolean isCainiaoFloatLayout(Context context, int resId) {
        synchronized (FLOAT_LAYOUT_CACHE) {
            Boolean cached = FLOAT_LAYOUT_CACHE.get(resId);
            if (cached != null) {
                return cached;
            }
        }
        boolean hit = false;
        try {
            if (context != null) {
                String name = context.getResources().getResourceEntryName(resId);
                hit = name != null && name.startsWith(CAINIAO_FLOAT_LAYOUT);
            }
        } catch (Throwable ignored) {
            // 非本包资源、或 id 已失效
        }
        synchronized (FLOAT_LAYOUT_CACHE) {
            FLOAT_LAYOUT_CACHE.put(resId, hit);
        }
        return hit;
    }

    /** 容器里（只扫一层）有没有被标记的广告悬浮球。 */
    private static boolean containsAdFloat(Object view) {
        if (!(view instanceof ViewGroup)) {
            return false;
        }
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) {
            View child = group.getChildAt(i);
            if (child != null && child.getTag(TAG_AD_FLOAT) != null) {
                return true;
            }
        }
        return false;
    }

    /* ==================== 菜鸟：界面精简 ==================== */

    /** 首页金刚区那一行的图标文案。服务端下发图标，没有稳定 id，只能按文案认这一行。 */
    private static final String[] CAINIAO_ICON_WORDS = {
            "裹酱", "万人团", "欢乐赢红包", "菜鸟回收", "更多"
    };

    /** 首页「大家都在逛」商品流所在 section。 */
    private static final String CLS_CAINIAO_FEEDS = "com.cainiao.wireless.homepage.v9.CNRecommendSection";

    /** 底部 tab 列表的唯一出口：{@code NavigationView.renderNavigationTabs} 从这里取。 */
    private static final String CLS_CAINIAO_NAV = "com.cainiao.commonlibrary.navigation.NavigationSupport";

    /** 要摘掉的底部 tab 标题。 */
    private static final String[] CAINIAO_BANNED_TAB_TITLES = {"发现"};

    /** 对应的 tab key，标题被改时兜底。 */
    private static final String[] CAINIAO_BANNED_TAB_KEYS = {"hudong", "discover", "find"};

    /** 标记「整个模块是本模块藏起来的」，与列表 item 的隐藏标记分开。 */
    private static final int TAG_MODULE_HIDDEN = 0x7669706c;

    private static int hookCainiaoUiCleanup(ClassLoader cl) {
        int n = 0;
        // 金刚区和商品流都在列表绑定阶段识别（见 maybeHide*）
        n += b(true);
        n += b(findFirstClass(cl, new String[]{CLS_CAINIAO_FEEDS}) != null);
        n += b(hookCainiaoTabRemoval(cl));
        n += b(hookCainiaoMineWeb(cl));
        return n;
    }

    /**
     * 我的页「热门活动」。
     *
     * <p>我的页整页是 UC WebView 里的 H5：常用功能、我的订单、热门活动都在 DOM 里，
     * 原生视图树只有一层 WebView。切 tab 不触发 Activity 生命周期，所以从 WebView 构造入手，
     * 页面加载完再注入脚本。
     *
     * <p>脚本只做「从标题起藏掉同级兄弟」这一件事，并且有一条硬约束：要藏的总高度超过
     * 视口 60% 就放弃——上一版按祖先高度找容器，结果把整页容器认成模块，整页都白了。
     */
    private static final String JS_CAINIAO_HOT_ACTIVITY =
            "(function(){if(window.__vipHookHot)return;window.__vipHookHot=1;"
            + "var runs=0,vh=window.innerHeight||800;"
            + "var hide=function(){"
            + "if(++runs>40)return;"
            + "var els=document.querySelectorAll('div,span,p,h2,h3,section');"
            + "for(var i=0;i<els.length;i++){var e=els[i];"
            + "if(e.childElementCount!==0)continue;"
            + "if((e.textContent||'').trim()!=='热门活动')continue;"
            + "var n=e;"
            + "for(var lvl=0;lvl<3&&n;lvl++){"
            + "var p=n.parentElement;if(!p)break;"
            + "var kids=Array.prototype.slice.call(p.children);"
            + "var idx=kids.indexOf(n);"
            + "if(idx>=0){for(var k=idx;k<kids.length;k++){"
            + "var r=kids[k].getBoundingClientRect();"
            + "if(r.height>vh*0.6)continue;"
            + "kids[k].style.setProperty('display','none','important');}}"
            + "n=p;}"
            + "return;}};"
            + "hide();"
            + "try{var t=null;"
            + "new MutationObserver(function(){"
            + "if(t)return;t=setTimeout(function(){t=null;runs=0;hide();},400);"
            + "}).observe(document.documentElement,{childList:true,subtree:true});}catch(e){}"
            + "setTimeout(hide,1500);setTimeout(hide,4000);})()";

    private static boolean hookCainiaoMineWeb(ClassLoader cl) {
        boolean ok = false;
        for (String name : new String[]{"com.uc.webview.export.WebView", "android.webkit.WebView"}) {
            Class<?> webView = findFirstClass(cl, new String[]{name});
            if (webView == null) {
                continue;
            }
            for (Constructor<?> ctor : webView.getDeclaredConstructors()) {
                ok |= hookMemberCompat(ctor, new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        final Object view = param.thisObject;
                        Handler handler = mainHandler();
                        for (final long delay : new long[]{1500, 3500, 7000, 12000}) {
                            handler.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    evalJavascript(view, JS_CAINIAO_HOT_ACTIVITY);
                                }
                            }, delay);
                        }
                    }
                }, "H5 容器构造");
            }
        }
        return ok;
    }

    /** 反射调 {@code evaluateJavascript}：android.webkit 与 UC 的实现类名不同。 */
    private static void evalJavascript(Object webView, String script) {
        for (Method m : webView.getClass().getMethods()) {
            if (!"evaluateJavascript".equals(m.getName())) {
                continue;
            }
            Class<?>[] types = m.getParameterTypes();
            if (types.length == 0 || types[0] != String.class) {
                continue;
            }
            try {
                m.invoke(webView, types.length == 1
                        ? new Object[]{script}
                        : new Object[]{script, null});
                return;
            } catch (Throwable ignored) {
                // 这个实现不支持，继续找下一个同名方法
            }
        }
    }

    /**
     * 金刚区识别：DX 横向滚动容器里的图标文案命中就整行隐藏。
     *
     * <p>这一行是 header 里 CubeX（DinamicX）渲染的图标区，服务端下发什么图标就画什么，
     * 没有可过滤的列表也没有稳定 id，只能靠文案认。命中后向上找到
     * {@code DXNativeRecyclerView}（DX 的滚动容器就是它）整行藏掉，避免只藏单个图标留一排空白。
     * 绑定那一刻文案还没写进去，所以延后 350ms 再看。
     */
    private static void maybeHideCainiaoIconScroller(final View itemView, Object holder) {
        if (holder == null || itemView == null) {
            return;
        }
        String holderName = holder.getClass().getName();
        if (!holderName.contains("DXScrollerLayout") && !holderName.contains("ScrollerAdapter")) {
            return;
        }
        itemView.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!containsCainiaoIconWord(collectAllTexts(itemView))) {
                    return;
                }
                View current = itemView;
                for (int depth = 0; depth < 5 && current != null; depth++) {
                    if (current.getClass().getName().contains("DXNativeRecyclerView")) {
                        // 图标行本身
                        hideModuleView(current, "首页金刚区");
                        // 行外壳（DXNativeFrameLayout）和再外面那层 DXRootView 都占着高度，
                        // 只藏行会留下一块页面背景色的空白，所以一路收到 CubeX 容器为止
                        View parent = asView(current.getParent());
                        while (parent != null
                                && !parent.getClass().getName().contains("CubeXLinerLayoutContainer")) {
                            hideModuleView(parent, "首页金刚区外层");
                            parent = asView(parent.getParent());
                        }
                        return;
                    }
                    current = asView(current.getParent());
                }
            }
        }, 350);
    }

    private static View asView(android.view.ViewParent parent) {
        return parent instanceof View ? (View) parent : null;
    }

    /** 首页商品流那一条 item 就是 CNRecommendView，绑定时整条藏掉。 */
    private static void maybeHideCainiaoFeedView(View view) {
        if (view != null && view.getClass().getName().contains("recommend.CNRecommendView")) {
            hideModuleView(view, "首页商品流");
        }
    }

    /** 底部 tab：把「发现」「我的」从列表里摘掉，剩下几个自动均分宽度。 */
    private static boolean hookCainiaoTabRemoval(ClassLoader cl) {
        Class<?> nav = findFirstClass(cl, new String[]{CLS_CAINIAO_NAV});
        Class<?> listener = findFirstClass(cl, new String[]{
                "com.cainiao.commonlibrary.navigation.listener.TabAdEntityChangeListener"});
        if (nav == null || listener == null) {
            plog(TAG + "未找到菜鸟 NavigationSupport，跳过底部 tab 移除");
            return false;
        }
        try {
            XposedHelpers.findAndHookMethod(nav, "newGetNavigationTabs",
                    listener, String.class, new XC_MethodHook() {
                        @Override
                        protected void afterHookedMethod(MethodHookParam param) {
                            Object result = param.getResult();
                            if (!(result instanceof List)) {
                                return;
                            }
                            ArrayList<Object> keep = new ArrayList<>();
                            int dropped = 0;
                            for (Object tab : (List<?>) result) {
                                if (isCainiaoBannedTab(tab)) {
                                    dropped++;
                                } else {
                                    keep.add(tab);
                                }
                            }
                            if (dropped == 0) {
                                return;
                            }
                            param.setResult(keep);
                            plog(TAG + "已移除底部 tab " + dropped + " 个，剩 " + keep.size() + " 个");
                        }
                    });
            return true;
        } catch (Throwable t) {
            plog(TAG + "tab 移除 hook 失败: " + t);
            return false;
        }
    }

    private static boolean isCainiaoBannedTab(Object tab) {
        if (tab == null) {
            return false;
        }
        try {
            Object title = XposedHelpers.callMethod(tab, "getTitle");
            if (title instanceof String) {
                String text = ((String) title).trim();
                for (String banned : CAINIAO_BANNED_TAB_TITLES) {
                    if (banned.equals(text)) {
                        return true;
                    }
                }
            }
            Object key = XposedHelpers.callMethod(tab, "getKey");
            if (key instanceof String) {
                for (String banned : CAINIAO_BANNED_TAB_KEYS) {
                    if (banned.equalsIgnoreCase((String) key)) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // 结构变了就当没命中
        }
        return false;
    }

    private static boolean containsCainiaoIconWord(String texts) {
        if (texts == null) {
            return false;
        }
        for (String word : CAINIAO_ICON_WORDS) {
            if (texts.contains(word)) {
                return true;
            }
        }
        return false;
    }

    /** 把一棵视图子树的文字拼起来，用于识别模块。 */
    private static String collectAllTexts(View view) {
        StringBuilder sb = new StringBuilder();
        appendTexts(view, sb, 0);
        return sb.toString();
    }

    private static void appendTexts(View view, StringBuilder sb, int depth) {
        if (view == null || depth > 3) {
            return;
        }
        if (view instanceof TextView) {
            CharSequence text = ((TextView) view).getText();
            if (text != null && text.length() > 0) {
                sb.append('[').append(text.toString().trim()).append(']');
                return;
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                appendTexts(group.getChildAt(i), sb, depth + 1);
            }
        }
    }

    /**
     * 把一个界面模块整体去掉：GONE + 高度压 0。
     *
     * <p>不动数据、不删视图；App 若把视图重置回可见，由调用点的重试兜住。
     */
    private static void hideModuleView(View view, String label) {
        if (view == null) {
            return;
        }
        try {
            if (view.getVisibility() != View.GONE) {
                view.setVisibility(View.GONE);
            }
            ViewGroup.LayoutParams lp = view.getLayoutParams();
            if (lp != null && lp.height != 0) {
                lp.height = 0;
                view.setLayoutParams(lp);
            }
            if (view.getTag(TAG_MODULE_HIDDEN) == null) {
                view.setTag(TAG_MODULE_HIDDEN, Boolean.TRUE);
                plog(TAG + "已隐藏模块: " + label);
            }
        } catch (Throwable ignored) {
            // 还没 attach 时改 LayoutParams 会抛，下次重试再来
        }
    }

    /* ==================== 通用工具 ==================== */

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