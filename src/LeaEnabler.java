import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothClass;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Looper;
import android.os.ParcelUuid;
import android.os.Process;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * android-lea-enabler (No-Root ADB / Shizuku CLI)
 *
 * Uses UID 2000 (com.android.shell) BLUETOOTH_PRIVILEGED permission to:
 *  1. Inspect bonded devices' CoD (0x4000), LE Audio UUIDs (184E/184F/1846/1844/1858), and profile policies.
 *  2. Force TRANSPORT_LE bonding for LE-First earbuds (e.g. Sony WF-1000XM6) that disable BR/EDR Secure Connections.
 *  3. Switch cleanly between LE Audio (LC3) and Classic Audio (LDAC/AAC/SBC) when OEM UI hides the LE Audio toggle.
 */
public class LeaEnabler {
    private static final int PROFILE_HEADSET = BluetoothProfile.HEADSET; // 1
    private static final int PROFILE_A2DP = BluetoothProfile.A2DP;       // 2
    private static final int PROFILE_LE_AUDIO = 22;                      // BluetoothProfile.LE_AUDIO
    private static final int PROFILE_VCP = 23;                           // BluetoothProfile.VOLUME_CONTROL
    private static final int PROFILE_CSIP = 25;                          // BluetoothProfile.CSIP_SET_COORDINATOR

    private static final int POLICY_FORBIDDEN = 0;
    private static final int POLICY_ALLOWED = 100;

    private static BluetoothAdapter createShellAdapter(Context[] outCtx) throws Exception {
        Class<?> atCls = Class.forName("android.app.ActivityThread");
        try {
            atCls.getMethod("initializeMainlineModules").invoke(null);
        } catch (Throwable ignored) {}
        Object at = atCls.getMethod("systemMain").invoke(null);
        Context sysCtx = (Context) atCls.getMethod("getSystemContext").invoke(at);
        Context pkgCtx = sysCtx.createPackageContext("com.android.shell", Context.CONTEXT_IGNORE_SECURITY);

        final AttributionSource attr = new AttributionSource.Builder(Process.myUid())
                .setPackageName("com.android.shell")
                .build();
        Context shellCtx = new ContextWrapper(pkgCtx) {
            @Override public Context getApplicationContext() { return this; }
            @Override public String getPackageName() { return "com.android.shell"; }
            @Override public String getOpPackageName() { return "com.android.shell"; }
            @Override public AttributionSource getAttributionSource() { return attr; }
        };

        Constructor<BluetoothManager> ctor = BluetoothManager.class.getDeclaredConstructor(Context.class);
        ctor.setAccessible(true);
        BluetoothManager bm = ctor.newInstance(shellCtx);
        BluetoothAdapter adapter = bm.getAdapter();

        Field fAttr = BluetoothAdapter.class.getDeclaredField("mAttributionSource");
        fAttr.setAccessible(true);
        fAttr.set(adapter, attr);

        outCtx[0] = shellCtx;
        return adapter;
    }

    private static BluetoothProfile getProxy(Context ctx, BluetoothAdapter adapter, int profileId) throws Exception {
        CountDownLatch latch = new CountDownLatch(1);
        AtomicReference<BluetoothProfile> ref = new AtomicReference<>();
        boolean ok = adapter.getProfileProxy(ctx, new BluetoothProfile.ServiceListener() {
            @Override public void onServiceConnected(int profile, BluetoothProfile proxy) {
                ref.set(proxy);
                latch.countDown();
            }
            @Override public void onServiceDisconnected(int profile) {}
        }, profileId);
        if (!ok || !latch.await(5, TimeUnit.SECONDS)) {
            return null;
        }
        return ref.get();
    }

    private static int getPolicy(BluetoothProfile proxy, BluetoothDevice dev) {
        if (proxy == null) return -99;
        try {
            Method m = proxy.getClass().getMethod("getConnectionPolicy", BluetoothDevice.class);
            return (Integer) m.invoke(proxy, dev);
        } catch (Throwable t) {
            return -99;
        }
    }

    private static boolean setPolicy(BluetoothProfile proxy, BluetoothDevice dev, int policy) {
        if (proxy == null) return false;
        try {
            Method m = proxy.getClass().getMethod("setConnectionPolicy", BluetoothDevice.class, int.class);
            return (Boolean) m.invoke(proxy, dev, policy);
        } catch (Throwable t) {
            System.out.println("  [WARN] setConnectionPolicy failed: " + t);
            return false;
        }
    }

    private static List<String> extractLeAudioUuids(BluetoothDevice dev) {
        List<String> hits = new ArrayList<>();
        ParcelUuid[] uuids = dev.getUuids();
        if (uuids == null) return hits;
        for (ParcelUuid pu : uuids) {
            String u = pu.toString().toUpperCase();
            if (u.startsWith("0000184E")) hits.add("184E(ASCS)");
            else if (u.startsWith("0000184F")) hits.add("184F(PACS/BASS)");
            else if (u.startsWith("00001846")) hits.add("1846(CSIS)");
            else if (u.startsWith("00001844")) hits.add("1844(VCS)");
            else if (u.startsWith("00001853")) hits.add("1853(CAS)");
            else if (u.startsWith("00001855")) hits.add("1855(TMAS)");
            else if (u.startsWith("00001858")) hits.add("1858(GMAS)");
        }
        return hits;
    }

    private static BluetoothDevice resolveDevice(BluetoothAdapter adapter, String query) {
        if (query.matches("(?i)^([0-9A-F]{2}:){5}[0-9A-F]{2}$")) {
            return adapter.getRemoteDevice(query.toUpperCase());
        }
        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
        String q = query.toLowerCase();
        BluetoothDevice fallback = null;
        if (bonded != null) {
            for (BluetoothDevice d : bonded) {
                String name = d.getName();
                if (name != null && name.toLowerCase().contains(q)) {
                    // Prefer the primary device that has CoD 0x4000 or 184E or BR/EDR UUIDs
                    if (!extractLeAudioUuids(d).isEmpty()) return d;
                    if (fallback == null) fallback = d;
                }
            }
        }
        return fallback;
    }

    private static String typeName(int t) {
        switch (t) {
            case BluetoothDevice.DEVICE_TYPE_CLASSIC: return "BR/EDR";
            case BluetoothDevice.DEVICE_TYPE_LE: return "LE";
            case BluetoothDevice.DEVICE_TYPE_DUAL: return "DUAL";
            default: return "UNKNOWN(" + t + ")";
        }
    }

    private static String stateName(int s) {
        switch (s) {
            case BluetoothProfile.STATE_DISCONNECTED: return "DISCONNECTED";
            case BluetoothProfile.STATE_CONNECTING: return "CONNECTING";
            case BluetoothProfile.STATE_CONNECTED: return "CONNECTED";
            case BluetoothProfile.STATE_DISCONNECTING: return "DISCONNECTING";
            default: return String.valueOf(s);
        }
    }

    private static void printDeviceSummary(BluetoothDevice d,
                                           BluetoothProfile lea, BluetoothProfile csip,
                                           BluetoothProfile vcp, BluetoothProfile a2dp, BluetoothProfile hfp) {
        BluetoothClass bc = d.getBluetoothClass();
        boolean codLea = bc != null && bc.hasService(0x4000);
        String codStr = bc != null ? String.format("0x%06X", bc.hashCode()) : "null";
        List<String> leaUuids = extractLeAudioUuids(d);

        System.out.println("------------------------------------------------------------");
        System.out.println(String.format("Device : %s  [%s]  type=%s  bond=%d",
                d.getAddress(), d.getName(), typeName(d.getType()), d.getBondState()));
        System.out.println(String.format("CoD    : %s (0x4000 LE_AUDIO bit = %b)", codStr, codLea));
        System.out.println("LE UUID: " + (leaUuids.isEmpty() ? "(none - needs LE-first pairing or unsupported)" : String.join(", ", leaUuids)));
        System.out.println(String.format("Policy : LE_AUDIO=%d(%s)  CSIP=%d  VCP=%d  |  A2DP=%d(%s)  HFP=%d(%s)",
                getPolicy(lea, d), lea != null ? stateName(lea.getConnectionState(d)) : "N/A",
                getPolicy(csip, d), getPolicy(vcp, d),
                getPolicy(a2dp, d), a2dp != null ? stateName(a2dp.getConnectionState(d)) : "N/A",
                getPolicy(hfp, d), hfp != null ? stateName(hfp.getConnectionState(d)) : "N/A"));
        System.out.flush();
    }

    private static void printUsage() {
        System.out.println("Usage:");
        System.out.println("  app_process64 /system/bin LeaEnabler list");
        System.out.println("  app_process64 /system/bin LeaEnabler status <MAC|NameSubstring>");
        System.out.println("  app_process64 /system/bin LeaEnabler bond-le <MAC>");
        System.out.println("  app_process64 /system/bin LeaEnabler to-lea <MAC|NameSubstring>");
        System.out.println("  app_process64 /system/bin LeaEnabler to-classic <MAC|NameSubstring>");
        System.out.flush();
    }

    public static void main(String[] args) {
        if (args.length == 0 || "help".equals(args[0]) || "--help".equals(args[0])) {
            printUsage();
            System.exit(0);
        }

        final String cmd = args[0];
        final String targetArg = args.length > 1 ? args[1] : null;

        try {
            Looper.prepareMainLooper();
            Context[] outCtx = new Context[1];
            BluetoothAdapter adapter = createShellAdapter(outCtx);
            Context ctx = outCtx[0];

            new Thread(() -> {
                BluetoothProfile lea = null, csip = null, vcp = null, a2dp = null, hfp = null;
                try {
                    lea = getProxy(ctx, adapter, PROFILE_LE_AUDIO);
                    csip = getProxy(ctx, adapter, PROFILE_CSIP);
                    vcp = getProxy(ctx, adapter, PROFILE_VCP);
                    a2dp = getProxy(ctx, adapter, PROFILE_A2DP);
                    hfp = getProxy(ctx, adapter, PROFILE_HEADSET);

                    if ("list".equals(cmd)) {
                        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                        System.out.println("Bonded devices: " + (bonded != null ? bonded.size() : 0));
                        if (bonded != null) {
                            for (BluetoothDevice d : bonded) {
                                printDeviceSummary(d, lea, csip, vcp, a2dp, hfp);
                            }
                        }
                    } else if ("status".equals(cmd)) {
                        if (targetArg == null) { printUsage(); System.exit(1); }
                        BluetoothDevice d = resolveDevice(adapter, targetArg);
                        if (d == null) { System.out.println("Device not found: " + targetArg); System.exit(2); }
                        printDeviceSummary(d, lea, csip, vcp, a2dp, hfp);
                    } else if ("bond-le".equals(cmd)) {
                        if (targetArg == null) { printUsage(); System.exit(1); }
                        BluetoothDevice d = adapter.getRemoteDevice(targetArg.toUpperCase());
                        System.out.println("Initiating createBond(TRANSPORT_LE) on " + d.getAddress() + " ...");
                        Method mCreateBond = BluetoothDevice.class.getMethod("createBond", int.class);
                        boolean ok = (Boolean) mCreateBond.invoke(d, BluetoothDevice.TRANSPORT_LE);
                        System.out.println("createBond(TRANSPORT_LE=2) -> " + ok);
                        System.out.flush();
                        if (!ok) System.exit(2);

                        int lastState = -1;
                        int lastLeaCount = -1;
                        for (int t = 1; t <= 25; t++) {
                            Thread.sleep(1000);
                            int st = d.getBondState();
                            int leaCnt = extractLeAudioUuids(d).size();
                            if (st != lastState || leaCnt != lastLeaCount) {
                                System.out.println(String.format("[t=%2ds] bondState=%d type=%s leAudioUuids=%d",
                                        t, st, typeName(d.getType()), leaCnt));
                                System.out.flush();
                                lastState = st;
                                lastLeaCount = leaCnt;
                            }
                            if (st == BluetoothDevice.BOND_BONDED && leaCnt > 0 && t >= 6) break;
                            if (st == BluetoothDevice.BOND_NONE && t >= 6) break;
                        }
                        printDeviceSummary(d, lea, csip, vcp, a2dp, hfp);
                    } else if ("to-lea".equals(cmd)) {
                        if (targetArg == null) { printUsage(); System.exit(1); }
                        BluetoothDevice d = resolveDevice(adapter, targetArg);
                        if (d == null) { System.out.println("Device not found: " + targetArg); System.exit(2); }
                        if (extractLeAudioUuids(d).isEmpty()) {
                            System.out.println("[WARN] Device has no cached LE Audio UUID (184E). Run 'bond-le <MAC>' first if connection fails.");
                        }
                        System.out.println("Switching " + d.getAddress() + " (" + d.getName() + ") -> LE Audio (LC3) ...");
                        setPolicy(a2dp, d, POLICY_FORBIDDEN);
                        setPolicy(hfp, d, POLICY_FORBIDDEN);
                        setPolicy(csip, d, POLICY_ALLOWED);
                        setPolicy(vcp, d, POLICY_ALLOWED);
                        setPolicy(lea, d, POLICY_ALLOWED);
                        Thread.sleep(3500);
                        printDeviceSummary(d, lea, csip, vcp, a2dp, hfp);
                    } else if ("to-classic".equals(cmd)) {
                        if (targetArg == null) { printUsage(); System.exit(1); }
                        BluetoothDevice d = resolveDevice(adapter, targetArg);
                        if (d == null) { System.out.println("Device not found: " + targetArg); System.exit(2); }
                        System.out.println("Switching " + d.getAddress() + " (" + d.getName() + ") -> Classic Audio (LDAC/AAC/SBC) ...");
                        setPolicy(lea, d, POLICY_FORBIDDEN);
                        setPolicy(csip, d, POLICY_FORBIDDEN);
                        setPolicy(vcp, d, POLICY_FORBIDDEN);
                        setPolicy(a2dp, d, POLICY_ALLOWED);
                        setPolicy(hfp, d, POLICY_ALLOWED);
                        Thread.sleep(3500);
                        printDeviceSummary(d, lea, csip, vcp, a2dp, hfp);
                    } else {
                        printUsage();
                        System.exit(1);
                    }
                    System.exit(0);
                } catch (Throwable t) {
                    t.printStackTrace(System.out);
                    System.out.flush();
                    System.exit(1);
                } finally {
                    if (lea != null) adapter.closeProfileProxy(PROFILE_LE_AUDIO, lea);
                    if (csip != null) adapter.closeProfileProxy(PROFILE_CSIP, csip);
                    if (vcp != null) adapter.closeProfileProxy(PROFILE_VCP, vcp);
                    if (a2dp != null) adapter.closeProfileProxy(PROFILE_A2DP, a2dp);
                    if (hfp != null) adapter.closeProfileProxy(PROFILE_HEADSET, hfp);
                }
            }).start();

            Looper.loop();
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.exit(1);
        }
    }
}
