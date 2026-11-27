import android.app.Activity;
import android.app.ActivityThread;
import android.app.Application;
import android.app.AppComponentFactory;
import android.app.LoadedApk;
import android.app.Service;
import android.app.ServiceRegistry;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.os.Parcel;
import com.macapk.loader.MacApkPackageManager;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Bare-JVM regressions for the AppComponentFactory component-construction
 * pipeline; no native runtime required. From the repository root:
 *
 *   javac -cp runtime/build/lib/android-framework.jar -d /tmp/acf-test debug/AppComponentFactoryTest.java
 *   MACAPK_LOG_LEVEL=99 java -Djava.awt.headless=true -cp /tmp/acf-test:runtime/build/lib/android-framework.jar AppComponentFactoryTest
 *
 * MACAPK_LOG_LEVEL=99 keeps NativeLog's native print() off the bare JVM (the
 * same setting the framework jar needs for any headless run).
 *
 * Covered, in order:
 *   1. AppComponentFactory.DEFAULT constructs plain components and answers
 *      InstantiationException for a DI class (the Class#newInstance contract
 *      CoreComponentFactory-style overriders depend on);
 *   2. ActivityThread.macapkGetAppFactory answers DEFAULT before any bind;
 *   3. macapkEnsureLoadedApk binds the manifest-declared factory and caches it;
 *   4. Instrumentation.newApplication routes through the bound factory
 *      (null-context AOSP deviation) and pins the process Application;
 *   5. Instrumentation.newActivity routes through the bound factory,
 *      including the empty-component-package normalization in getFactory;
 *   6. ServiceRegistry.ensureLive constructs through the bound factory and
 *      keeps one live instance per class;
 *   7. the provider/receiver entry points Boot's installAutoInitProviders and
 *      Context.macapkRunManifestReceiver call;
 *   8. ApplicationInfo parceling + copy keep appComponentFactory;
 *   9. MacApkPackageManager expands <application
 *      android:appComponentFactory=".RelativeName"> against the package name
 *      (and passes an absolute class name through untouched).
 *
 * The DI components have NO no-arg constructor on purpose: the DEFAULT
 * factory's Class#newInstance primitive cannot build them, so any DI instance
 * in an assertion is proof the custom factory (not a stray reflective path)
 * produced it.
 */
public final class AppComponentFactoryTest {

    private static int checks;
    private static int failures;

    // ---- components WITH public no-arg ctors: the DEFAULT factory builds these ----
    public static class PlainApp extends Application {}
    public static class PlainActivity extends Activity {}
    public static class PlainService extends Service {}
    public static class PlainProvider extends ContentProvider {
        @Override public boolean onCreate() { return true; }
    }
    public static class PlainReceiver extends BroadcastReceiver {
        @Override public void onReceive(Context context, Intent intent) {}
    }

    // ---- DI-style components: only a (String) ctor, constructible ONLY through
    // a custom factory. ----
    public static class DiApp extends Application {
        public final String tag;
        public DiApp(String tag) { this.tag = tag; }
    }
    public static class DiActivity extends Activity {
        public final String tag;
        public DiActivity(String tag) { this.tag = tag; }
    }
    public static class DiService extends Service {
        public final String tag;
        public DiService(String tag) { this.tag = tag; }
    }
    public static class DiProvider extends ContentProvider {
        public final String tag;
        public DiProvider(String tag) { this.tag = tag; }
        @Override public boolean onCreate() { return true; }
    }
    public static class DiReceiver extends BroadcastReceiver {
        public final String tag;
        public DiReceiver(String tag) { this.tag = tag; }
        @Override public void onReceive(Context context, Intent intent) {}
    }

    /** The manifest-declared factory every pipeline test binds. Each
     *  instantiate* counts exactly one call and builds the DI components
     *  directly; anything else falls back to super (the DEFAULT bodies), so
     *  the plain-class assertions also travel through this factory. */
    public static class DiFactory extends AppComponentFactory {
        static int appCalls, activityCalls, serviceCalls, providerCalls, receiverCalls;
        static void reset() {
            appCalls = activityCalls = serviceCalls = providerCalls = receiverCalls = 0;
        }
        @Override public Application instantiateApplication(ClassLoader cl, String className)
                throws InstantiationException, IllegalAccessException, ClassNotFoundException {
            appCalls++;
            if ("AppComponentFactoryTest$DiApp".equals(className)) return new DiApp("app");
            return super.instantiateApplication(cl, className);
        }
        @Override public Activity instantiateActivity(ClassLoader cl, String className, Intent intent)
                throws InstantiationException, IllegalAccessException, ClassNotFoundException {
            activityCalls++;
            if ("AppComponentFactoryTest$DiActivity".equals(className)) return new DiActivity("activity");
            return super.instantiateActivity(cl, className, intent);
        }
        @Override public Service instantiateService(ClassLoader cl, String className, Intent intent)
                throws InstantiationException, IllegalAccessException, ClassNotFoundException {
            serviceCalls++;
            if ("AppComponentFactoryTest$DiService".equals(className)) return new DiService("service");
            return super.instantiateService(cl, className, intent);
        }
        @Override public ContentProvider instantiateProvider(ClassLoader cl, String className)
                throws InstantiationException, IllegalAccessException, ClassNotFoundException {
            providerCalls++;
            if ("AppComponentFactoryTest$DiProvider".equals(className)) return new DiProvider("provider");
            return super.instantiateProvider(cl, className);
        }
        @Override public BroadcastReceiver instantiateReceiver(ClassLoader cl, String className, Intent intent)
                throws InstantiationException, IllegalAccessException, ClassNotFoundException {
            receiverCalls++;
            if ("AppComponentFactoryTest$DiReceiver".equals(className)) return new DiReceiver("receiver");
            return super.instantiateReceiver(cl, className, intent);
        }
    }

    private interface Block { void run() throws Throwable; }

    public static void main(String[] args) throws Throwable {
        run("DEFAULT factory constructs plain components and keeps the Class#newInstance shape",
                AppComponentFactoryTest::defaultFactory);
        run("macapkGetAppFactory answers DEFAULT before any bind", AppComponentFactoryTest::unboundIsDefault);
        run("macapkEnsureLoadedApk binds and caches the manifest factory",
                AppComponentFactoryTest::bindFactory);
        run("Instrumentation.newApplication routes through the bound factory",
                AppComponentFactoryTest::newApplication);
        run("Instrumentation.newActivity routes through the bound factory (incl. empty pkg)",
                AppComponentFactoryTest::newActivity);
        run("ServiceRegistry.ensureLive constructs through the bound factory",
                AppComponentFactoryTest::ensureLive);
        run("provider and receiver factory entry points", AppComponentFactoryTest::providerReceiver);
        run("ApplicationInfo parcels and copies appComponentFactory", AppComponentFactoryTest::parcel);
        run("MacApkPackageManager expands .RelativeName and passes absolute names through",
                AppComponentFactoryTest::pmExpansion);
        if (failures != 0) {
            throw new AssertionError(failures + " appComponentFactory regression(s) failed; "
                    + checks + " checks reached");
        }
        System.out.println("AppComponentFactoryTest PASS: " + checks + " checks");
    }

    private static void run(String name, Block test) {
        try {
            test.run();
            System.out.println("PASS " + name);
        } catch (Throwable error) {
            failures++;
            System.err.println("FAIL " + name + ": " + error);
        }
    }

    private static void check(boolean condition, String message) {
        checks++;
        if (!condition) throw new AssertionError(message);
    }

    /** The exception SHAPE is part of the contract: super.instantiateXxx()
     *  rethrows Class#newInstance's InstantiationException/IllegalAccessException
     *  unwrapped (AppComponentFactory's header documents why), so an overridder
     *  that catches those checked types around a super call keeps working. */
    private static void expectThrows(Class<? extends Throwable> type, String message, Block body) {
        checks++;
        try {
            body.run();
        } catch (Throwable t) {
            if (type.isInstance(t)) return;
            throw new AssertionError(message + " -- expected " + type.getName() + ", got " + t);
        }
        throw new AssertionError(message + " -- nothing thrown");
    }

    private static ClassLoader loader() {
        return AppComponentFactoryTest.class.getClassLoader();
    }

    private static void defaultFactory() throws Throwable {
        AppComponentFactory f = AppComponentFactory.DEFAULT;
        ClassLoader cl = loader();
        check(f.instantiateApplication(cl, "AppComponentFactoryTest$PlainApp") instanceof PlainApp,
                "DEFAULT instantiateApplication builds a plain Application");
        check(f.instantiateActivity(cl, "AppComponentFactoryTest$PlainActivity", null) instanceof PlainActivity,
                "DEFAULT instantiateActivity builds a plain Activity");
        check(f.instantiateService(cl, "AppComponentFactoryTest$PlainService", null) instanceof PlainService,
                "DEFAULT instantiateService builds a plain Service");
        check(f.instantiateProvider(cl, "AppComponentFactoryTest$PlainProvider") instanceof PlainProvider,
                "DEFAULT instantiateProvider builds a plain ContentProvider");
        check(f.instantiateReceiver(cl, "AppComponentFactoryTest$PlainReceiver", null) instanceof PlainReceiver,
                "DEFAULT instantiateReceiver builds a plain BroadcastReceiver");
        check(f.instantiateClassLoader(cl, null) == cl,
                "DEFAULT instantiateClassLoader returns the loader unchanged");
        expectThrows(InstantiationException.class,
                "DEFAULT answers InstantiationException for a class without a no-arg ctor",
                () -> f.instantiateApplication(cl, "AppComponentFactoryTest$DiApp"));
        expectThrows(ClassNotFoundException.class,
                "DEFAULT propagates ClassNotFoundException",
                () -> f.instantiateApplication(cl, "com.example.NoSuchClass"));
    }

    private static void unboundIsDefault() {
        check(ActivityThread.currentActivityThread().macapkGetAppFactory() == AppComponentFactory.DEFAULT,
                "macapkGetAppFactory before any bind answers the stock factory");
    }

    private static void bindFactory() {
        ActivityThread at = ActivityThread.currentActivityThread();
        LoadedApk apk = at.macapkEnsureLoadedApk("com.test.acf", "AppComponentFactoryTest$DiApp",
                                                 "AppComponentFactoryTest$DiFactory", loader());
        check(apk != null, "macapkEnsureLoadedApk returns the bound LoadedApk");
        check(at.macapkEnsureLoadedApk("com.test.acf", "AppComponentFactoryTest$DiApp",
                                       "AppComponentFactoryTest$DiFactory", loader()) == apk,
                "a second bind returns the same LoadedApk (single bind per process)");
        AppComponentFactory f = at.macapkGetAppFactory();
        check(f instanceof DiFactory,
                "macapkGetAppFactory is the manifest-declared factory");
        check(at.macapkGetAppFactory() == f, "the factory instance is cached, not rebuilt");
        DiFactory.reset();
    }

    private static void newApplication() throws Throwable {
        ActivityThread at = ActivityThread.currentActivityThread();
        DiFactory.reset();
        Application app = at.getInstrumentation().newApplication(
                loader(), "AppComponentFactoryTest$DiApp", /*context=*/ null);
        check(app instanceof DiApp, "newApplication builds the DI Application via the factory");
        check(DiFactory.appCalls == 1, "factory instantiateApplication ran exactly once");
        Application.macapkSetProcessApplication(app);
        check(Application.macapk_get() == app, "macapkSetProcessApplication pins the process Application");
        Application plain = at.getInstrumentation().newApplication(
                loader(), "AppComponentFactoryTest$PlainApp", /*context=*/ null);
        check(plain instanceof PlainApp, "the factory's super path still builds plain classes");
        check(DiFactory.appCalls == 2, "the super fallback also travels through the factory");
    }

    private static void newActivity() throws Throwable {
        ActivityThread at = ActivityThread.currentActivityThread();
        DiFactory.reset();
        Intent matched = new Intent().setClassName("com.test.acf", "AppComponentFactoryTest$DiActivity");
        Activity act = at.getInstrumentation().newActivity(loader(), "AppComponentFactoryTest$DiActivity", matched);
        check(act instanceof DiActivity, "newActivity builds the DI Activity via the bound factory");
        check(DiFactory.activityCalls == 1, "factory instantiateActivity ran exactly once");
        check(act.getIntent() == matched, "macapkAttach stored the launch intent");
        check(act.getApplication() == Application.macapk_get(),
                "macapkAttach wired the process Application");
        Intent emptyPkg = new Intent().setComponent(
                new ComponentName("", "AppComponentFactoryTest$DiActivity"));
        check(at.getInstrumentation().newActivity(loader(), "AppComponentFactoryTest$DiActivity", emptyPkg)
                instanceof DiActivity,
                "an empty component package normalizes to the bound factory");
        check(at.getInstrumentation().newActivity(loader(), "AppComponentFactoryTest$PlainActivity", null)
                instanceof PlainActivity,
                "a null intent (pkg null) still routes through the bound factory's super");
        check(DiFactory.activityCalls == 3, "all three newActivity calls went through the factory");
    }

    private static void ensureLive() {
        DiFactory.reset();
        Service svc = ServiceRegistry.ensureLive(null, "AppComponentFactoryTest$DiService");
        check(svc instanceof DiService, "ensureLive built the DI Service via the bound factory");
        check(DiFactory.serviceCalls == 1, "factory instantiateService ran exactly once");
        check(ServiceRegistry.ensureLive(null, "AppComponentFactoryTest$DiService") == svc,
                "a second ensureLive returns the live instance");
        check(DiFactory.serviceCalls == 1, "no second construction while the service is live");
    }

    private static void providerReceiver() throws Throwable {
        ActivityThread at = ActivityThread.currentActivityThread();
        ClassLoader cl = loader();
        DiFactory.reset();
        ContentProvider provider = at.macapkGetAppFactory()
                .instantiateProvider(cl, "AppComponentFactoryTest$DiProvider");
        check(provider instanceof DiProvider,
                "instantiateProvider builds the DI provider (Boot.installAutoInitProviders path)");
        check(DiFactory.providerCalls == 1, "factory instantiateProvider ran exactly once");
        BroadcastReceiver receiver = at.macapkGetAppFactory()
                .instantiateReceiver(cl, "AppComponentFactoryTest$DiReceiver", null);
        check(receiver instanceof DiReceiver,
                "instantiateReceiver builds the DI receiver (Context.macapkRunManifestReceiver path)");
        check(DiFactory.receiverCalls == 1, "factory instantiateReceiver ran exactly once");
    }

    private static void parcel() {
        ApplicationInfo info = new ApplicationInfo();
        info.packageName = "com.test.acf";
        info.processName = "com.test.acf";
        info.appComponentFactory = "com.test.acf.DiFactory";
        info.minSdkVersion = 26;
        info.targetSdkVersion = 34;
        info.sourceDir = "/tmp/acf/base.apk";
        info.publicSourceDir = info.sourceDir;
        info.dataDir = "/tmp/acf/data";
        Parcel p = Parcel.obtain();
        try {
            info.writeToParcel(p, 0);
            p.setDataPosition(0);
            ApplicationInfo out = ApplicationInfo.CREATOR.createFromParcel(p);
            check("com.test.acf.DiFactory".equals(out.appComponentFactory),
                    "appComponentFactory survives parceling");
            check("com.test.acf".equals(out.packageName), "packageName survives parceling");
            check(out.targetSdkVersion == 34 && out.minSdkVersion == 26,
                    "sdk levels survive parceling");
        } finally {
            p.recycle();
        }
        ApplicationInfo copy = new ApplicationInfo(info);
        check("com.test.acf.DiFactory".equals(copy.appComponentFactory),
                "the copy constructor keeps appComponentFactory");
    }

    private static void pmExpansion() throws Throwable {
        // makeAppInfo is private and manifest-bound by design; reflect into it
        // rather than dragging a full APK fixture into a bare-JVM test.
        java.lang.reflect.Method makeAppInfo = MacApkPackageManager.class
                .getDeclaredMethod("makeAppInfo", int.class);
        makeAppInfo.setAccessible(true);

        Path relativeDir = Files.createTempDirectory("acf-relative");
        writeApkFixture(relativeDir, ".RelativeFactory");
        MacApkPackageManager relativePm = new MacApkPackageManager(
                "com.test.acf", relativeDir.resolve("base.apk").toString(),
                relativeDir.toString(), null);
        ApplicationInfo relative = (ApplicationInfo) makeAppInfo.invoke(relativePm, 0);
        check("com.test.acf.RelativeFactory".equals(relative.appComponentFactory),
                "a leading . expands against the package name");
        check("com.test.acf".equals(relative.packageName), "makeAppInfo reports the package name");

        Path absoluteDir = Files.createTempDirectory("acf-absolute");
        writeApkFixture(absoluteDir, "com.other.AbsoluteFactory");
        MacApkPackageManager absolutePm = new MacApkPackageManager(
                "com.test.acf", absoluteDir.resolve("base.apk").toString(),
                absoluteDir.toString(), null);
        ApplicationInfo absolute = (ApplicationInfo) makeAppInfo.invoke(absolutePm, 0);
        check("com.other.AbsoluteFactory".equals(absolute.appComponentFactory),
                "an absolute factory class name passes through untouched");
    }

    /** A minimal apktool-decode layout: <dataDir>/_apkt/AndroidManifest.xml (the
     *  TEXT manifest manifest() reads) plus a one-entry base.apk beside it (a
     *  real zip, so the split-set probes never trip on a malformed file). */
    private static void writeApkFixture(Path dataDir, String factoryName) throws Exception {
        Path apkt = dataDir.resolve("_apkt");
        Files.createDirectories(apkt);
        String xml = "<manifest package=\"com.test.acf\""
                + " xmlns:android=\"http://schemas.android.com/apk/res/android\">\n"
                + "  <application android:appComponentFactory=\"" + factoryName + "\" />\n"
                + "</manifest>\n";
        Files.write(apkt.resolve("AndroidManifest.xml"), xml.getBytes(StandardCharsets.UTF_8));
        Path apk = dataDir.resolve("base.apk");
        try (ZipOutputStream zos = new ZipOutputStream(Files.newOutputStream(apk))) {
            zos.putNextEntry(new ZipEntry("empty"));
            zos.closeEntry();
        }
    }
}
