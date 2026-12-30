import com.personalserver.app.device.*;
import com.personalserver.app.hub.Notice;
import com.personalserver.app.hub.NoticeHandler;
import com.personalserver.app.storage.LocalStorageProvider;
import com.personalserver.app.storage.LocationKind;
import com.personalserver.app.storage.StorageInfo;
import com.personalserver.app.storage.StorageException;
import com.personalserver.app.commonstorage.CommonEngine;
import com.personalserver.app.commonstorage.CommonSync;
import com.personalserver.app.commonstorage.CsEntry;
import com.personalserver.app.commonstorage.CsHandler;
import com.personalserver.app.commonstorage.MemoryMetaStore;
import com.personalserver.app.commonstorage.ScanResult;
import com.personalserver.app.commonstorage.SyncReport;
import com.personalserver.app.storage.CancelToken;
import kotlin.Unit;

import java.io.*;
import java.net.InetAddress;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;

/**
 * A scriptable "Android phone" built from the REAL Android classes (com.personalserver.app.device.*), so the Windows code can be
 * tested against what Android actually does. The test program drives it with one command per line on stdin; every answer is one line
 * (or a few) on stdout. Nothing here re-implements the protocol: it only calls the production classes.
 *
 * Commands (arguments are space separated; values that may contain spaces are URL-encoded):
 *   identity                         -> IDENTITY <pkB64> <deviceId>
 *   host-start                       -> HOST <port> <root>             starts a LanHost on loopback serving a seeded folder
 *   trust <name> <pkB64> <mayChange> -> OK
 *   allow-change <deviceId> <0|1>    -> OK
 *   sharing <0|1>                    -> OK
 *   offer                            -> OFFER <qrText urlenc> <typed>
 *   file-sha <rel>                   -> SHA <rel> <size> <sha256hex> | MISSING <rel>
 *   write-file <rel> <size> <seed>   -> OK         creates a deterministic file (byte i = (i*seed) & 0xFF) in the served folder
 *   connect <port> <hostPkB64>       -> CONNECTED | CONNECT_FAILED <msg>
 *   rpc <type> <k=v&k=v|-> <bodyHex|-> -> ENTRY ... lines, then RESULT <type> <fields> <bodyLen> <bodySha256> | RPC_ERROR <kind> <msg>
 *   pair-scan <qrOrTyped urlenc> <host:port|-> <myPort> -> PAIRED <deviceId> <name> | PAIR_FAILED <msg>
 *   (the host also prints NOTICE_EVENT <deviceId> <kind> whenever a paired device tells it something changed)
 *   trusted                          -> TRUSTED <id> <name urlenc> <commonStorage> <mayChange> ... one per device
 *
 * Common Storage (the REAL com.personalserver.app.commonstorage classes; settle time 0 so files count at once):
 *   cs-start <nameEnc>               -> CS_READY <root>      creates the engine + handler (call host-start first; also trust peers with the cs flag)
 *   cs-write <relEnc> <size> <seed> <mtimeMs>  -> OK         file whose byte i is (i*seed)
 *   cs-text <relEnc> <textEnc> <mtimeMs>       -> OK
 *   cs-mkdir <relEnc> | cs-remove <relEnc>     -> OK         (remove is a plain delete; the next scan records it)
 *   cs-many <prefixEnc> <count> <mtimeMs>      -> OK         <count> one-byte files prefix/f<i>.txt
 *   cs-free <bytes|-1>               -> OK                   pretend this much free space (-1 = real)
 *   cs-scan                          -> SCAN <changed> <deleted> <skipped>
 *   cs-tree                          -> CSFILE <relEnc> <size> <sha> | CSDIR <relEnc> ... END   (what is on disk)
 *   cs-entries                       -> CSENTRY <pathEnc> <dir> <deleted> <size> <mtime> <hash|-> <vv> <authorEnc> ... END
 *   cs-sync <peerId>                 -> SYNC pulled pushed conflicts deletions unchanged paused bytes cancelled <failedEnc,..|-> | SYNC_ERROR <kind> <msgEnc>
 *   quit
 */
public class AndroidPeer {
    static final SoftwareSigner signer = SoftwareSigner.Companion.generate();
    static final MemoryTrustStore trust = new MemoryTrustStore();
    static LanHost host;
    static volatile boolean sharing = true;
    static volatile PairingOffer offer;
    static File root;
    static RpcClient client;
    static CommonEngine cs;
    static CsHandler csHandler;
    static File csRoot;
    static volatile long csFree = -1;
    static final PrintStream out = new PrintStream(new FileOutputStream(FileDescriptor.out), true, StandardCharsets.UTF_8);

    static String b64(byte[] b) { return Base64.getUrlEncoder().withoutPadding().encodeToString(b); }
    static byte[] unb64(String s) { return Base64.getUrlDecoder().decode(s); }
    static String hex(byte[] b) { StringBuilder sb = new StringBuilder(); for (byte x : b) sb.append(String.format("%02x", x)); return sb.toString(); }
    static byte[] unhex(String s) { byte[] r = new byte[s.length() / 2]; for (int i = 0; i < r.length; i++) r[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16); return r; }
    static String enc(String s) { return URLEncoder.encode(s, StandardCharsets.UTF_8); }
    static String dec(String s) { return URLDecoder.decode(s, StandardCharsets.UTF_8); }
    static String sha(byte[] b) throws Exception { return hex(MessageDigest.getInstance("SHA-256").digest(b)); }

    static byte[] det(int size, int seed) { byte[] b = new byte[size]; for (int i = 0; i < size; i++) b[i] = (byte) (i * seed); return b; }

    static void seed() throws Exception {
        write("Download/a.txt", "hello".getBytes(StandardCharsets.UTF_8));
        write("Download/big.bin", det(1_300_000, 7));
        write("Download/ä ü.txt", "unicode name".getBytes(StandardCharsets.UTF_8));
        write("Download/sub/b.bin", det(10, 1));
        write(".FileManager/secret.txt", "hidden".getBytes(StandardCharsets.UTF_8));
    }

    static void write(String rel, byte[] data) throws Exception {
        File f = new File(root, rel); f.getParentFile().mkdirs(); Files.write(f.toPath(), data);
    }

    public static void main(String[] args) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            line = line.trim();
            if (line.isEmpty()) continue;
            String[] p = line.split(" ");
            try {
                if (!handle(p)) break;
            } catch (Throwable t) {
                out.println("ERROR " + enc(t.getClass().getSimpleName() + ": " + t.getMessage()));
            }
        }
        if (host != null) host.stop();
        if (client != null) client.close();
        System.exit(0);
    }

    static TrustedDevice device(String id, String name, byte[] pk, boolean mayChange, boolean commonStorage) {
        return new TrustedDevice(id, name, pk, System.currentTimeMillis(), commonStorage, mayChange);
    }

    static boolean handle(String[] p) throws Exception {
        switch (p[0]) {
            case "quit": return false;
            case "identity":
                out.println("IDENTITY " + b64(signer.getPublicKey()) + " " + Crypto.INSTANCE.deviceId(signer.getPublicKey()));
                return true;
            case "host-start": {
                root = Files.createTempDirectory("androidpeer").toFile();
                seed();
                LocalStorageProvider provider = new LocalStorageProvider("phone", "This phone", LocationKind.PHONE, root,
                        f -> new StorageInfo(f.getTotalSpace(), f.getUsableSpace(), null), n -> "application/octet-stream", false);
                ProviderHostFiles files = new ProviderHostFiles(provider, new HashSet<>(Arrays.asList(".PersonalServer", ".FileManager", ".UniversalFiles")), null, null);
                FileRequestHandler fileHandler = new FileRequestHandler(files,
                        peer -> { TrustedDevice d = trust.get(peer.getDeviceId()); return d != null && d.getMayChange(); },
                        peer -> { out.println("CHANGE_ASKED " + peer.getDeviceId()); return Unit.INSTANCE; },
                        new UploadBook());
                NoticeHandler notices = new NoticeHandler(trust, (id, kind) -> { out.println("NOTICE_EVENT " + id + " " + kind); return Unit.INSTANCE; });
                SharingOffHandler off = new SharingOffHandler(peer -> { out.println("SHARING_ASKED " + peer.getDeviceId()); return Unit.INSTANCE; });
                host = new LanHost(signer, trust, () -> "Android test phone",
                        () -> {
                            List<RequestHandler> l = new ArrayList<>(); l.add(notices);       // answered whether or not sharing is on, as in the app
                            if (!sharing) { l.add(off); return l; }
                            l.add(fileHandler); if (csHandler != null) l.add(csHandler); return l;
                        },
                        () -> offer,
                        d -> { out.println("PAIRED_EVENT " + d.getDeviceId() + " " + enc(d.getName())); return Unit.INSTANCE; },
                        () -> true, System::currentTimeMillis,
                        (d, e) -> { out.println("ENDPOINT_EVENT " + d.getDeviceId() + " " + e.getHost() + " " + e.getPort()); return Unit.INSTANCE; });
                int port = host.start(0, InetAddress.getLoopbackAddress());
                out.println("HOST " + port + " " + enc(root.getAbsolutePath()));
                return true;
            }
            case "trust": {
                byte[] pk = unb64(p[2]);
                trust.put(device(Crypto.INSTANCE.deviceId(pk), dec(p[1]), pk, p[3].equals("1"), p.length > 4 && p[4].equals("1")));
                out.println("OK"); return true;
            }
            case "allow-change": {
                TrustedDevice d = trust.get(p[1]);
                trust.put(new TrustedDevice(d.getDeviceId(), d.getName(), d.getPublicKey(), d.getPairedAt(), d.getCommonStorage(), p[2].equals("1")));
                out.println("OK"); return true;
            }
            case "sharing": sharing = p[1].equals("1"); out.println("OK"); return true;
            case "offer": {
                offer = Pairing.INSTANCE.newOffer(System.currentTimeMillis(), Pairing.TTL_MS);
                String fp = PairingLink.Companion.fingerprintOf(Crypto.INSTANCE.deviceId(signer.getPublicKey()));
                PairingLink link = new PairingLink("Android test phone", fp, offer.getCode(), offer.getExpiresAt(),
                        Collections.singletonList(new Endpoint("127.0.0.1", host.getPort())));
                out.println("OFFER " + enc(link.toQrText()) + " " + link.toTypedCode());
                return true;
            }
            case "file-sha": {
                File f = new File(root, dec(p[1]));
                if (!f.isFile()) { out.println("MISSING " + p[1]); return true; }
                byte[] data = Files.readAllBytes(f.toPath());
                out.println("SHA " + p[1] + " " + data.length + " " + sha(data));
                return true;
            }
            case "write-file": write(dec(p[1]), det(Integer.parseInt(p[2]), Integer.parseInt(p[3]))); out.println("OK"); return true;
            case "connect": {
                byte[] hostPk = unb64(p[2]);
                TrustedDevice expected = new TrustedDevice(Crypto.INSTANCE.deviceId(hostPk), "Windows test PC", hostPk, 1L, false, false);
                try {
                    if (client != null) { try { client.close(); } catch (Exception ignored) { } client = null; }
                    client = LanClient.INSTANCE.connect(Collections.singletonList(new Endpoint("127.0.0.1", Integer.parseInt(p[1]))), signer, expected);
                    out.println("CONNECTED");
                } catch (Exception e) { out.println("CONNECT_FAILED " + enc(String.valueOf(e.getMessage()))); }
                return true;
            }
            case "rpc": return rpc(p);
            case "pair-scan": {
                PairingLink link = p[1].contains(";") || p[1].contains("%3B") ? PairingLink.Companion.parseQr(dec(p[1])) : PairingLink.Companion.parseTyped(dec(p[1]), Long.MAX_VALUE);
                if (link == null) { out.println("PAIR_FAILED " + enc("could not parse the code")); return true; }
                List<Endpoint> eps = new ArrayList<>();
                if (!p[2].equals("-")) { Endpoint e = Endpoint.Companion.parse(p[2]); if (e != null) eps.add(e); }
                try {
                    TrustedDevice d = LanClient.INSTANCE.pair(link, eps, signer, "Android test phone", System.currentTimeMillis(), Integer.parseInt(p[3]));
                    trust.put(d);
                    out.println("PAIRED " + d.getDeviceId() + " " + enc(d.getName()));
                } catch (Exception e) { out.println("PAIR_FAILED " + enc(String.valueOf(e.getMessage()))); }
                return true;
            }
            case "trusted": {
                for (TrustedDevice d : trust.all())
                    out.println("TRUSTED " + d.getDeviceId() + " " + enc(d.getName()) + " " + (d.getCommonStorage() ? 1 : 0) + " " + (d.getMayChange() ? 1 : 0));
                out.println("END"); return true;
            }

            case "cs-start": {
                csRoot = Files.createTempDirectory("androidcs").toFile();
                cs = new CommonEngine(csRoot, null, Crypto.INSTANCE.deviceId(signer.getPublicKey()), dec(p[1]), new MemoryMetaStore(),
                        () -> System.currentTimeMillis(), f -> csFree >= 0 ? csFree : f.getUsableSpace(), 200L * 1024 * 1024, 0L);
                csHandler = new CsHandler(cs, trust, () -> true);
                out.println("CS_READY " + enc(cs.getRoot().getAbsolutePath()));
                return true;
            }
            case "cs-write": {
                File f = new File(csRoot, dec(p[1])); f.getParentFile().mkdirs();
                Files.write(f.toPath(), det(Integer.parseInt(p[2]), Integer.parseInt(p[3]))); f.setLastModified(Long.parseLong(p[4]));
                out.println("OK"); return true;
            }
            case "cs-text": {
                File f = new File(csRoot, dec(p[1])); f.getParentFile().mkdirs();
                Files.write(f.toPath(), dec(p[2]).getBytes(StandardCharsets.UTF_8)); f.setLastModified(Long.parseLong(p[3]));
                out.println("OK"); return true;
            }
            case "cs-mkdir": new File(csRoot, dec(p[1])).mkdirs(); out.println("OK"); return true;
            case "cs-remove": {
                File f = new File(csRoot, dec(p[1]));
                if (f.isDirectory()) deleteTree(f); else f.delete();
                out.println("OK"); return true;
            }
            case "cs-many": {
                long mt = Long.parseLong(p[3]);
                for (int i = 0; i < Integer.parseInt(p[2]); i++) {
                    File f = new File(csRoot, dec(p[1]) + "/f" + i + ".txt"); f.getParentFile().mkdirs();
                    Files.write(f.toPath(), new byte[]{(byte) ('a' + (i % 26))}); f.setLastModified(mt);
                }
                out.println("OK"); return true;
            }
            case "cs-free": csFree = Long.parseLong(p[1]); out.println("OK"); return true;
            case "cs-scan": {
                ScanResult r = cs.scan();
                out.println("SCAN " + r.getChanged() + " " + r.getDeleted() + " " + r.getSkipped());
                return true;
            }
            case "cs-tree": {
                List<String> lines = new ArrayList<>();
                walk(csRoot, "", lines);
                Collections.sort(lines);
                for (String l : lines) out.println(l);
                out.println("END"); return true;
            }
            case "cs-entries": {
                for (CsEntry e : cs.snapshot())
                    out.println("CSENTRY " + enc(e.getPath()) + " " + (e.isDir() ? 1 : 0) + " " + (e.getDeleted() ? 1 : 0) + " " + e.getSize() + " " + e.getMtime() + " "
                            + (e.getHash().isEmpty() ? "-" : e.getHash()) + " " + (e.getVv().encode().isEmpty() ? "-" : enc(e.getVv().encode())) + " " + enc(e.getAuthor()));
                out.println("END"); return true;
            }
            case "cs-sync": {
                try {
                    SyncReport r = new CommonSync(cs, client, p[1]).run(new CancelToken(), pr -> Unit.INSTANCE);
                    StringBuilder failed = new StringBuilder();
                    for (String f : r.getFailed()) { if (failed.length() > 0) failed.append(','); failed.append(enc(f)); }
                    out.println("SYNC " + r.getPulled() + " " + r.getPushed() + " " + r.getConflicts() + " " + r.getDeletions() + " " + r.getUnchanged() + " " + r.getPaused()
                            + " " + r.getBytes() + " " + (r.getCancelled() ? 1 : 0) + " " + (failed.length() == 0 ? "-" : failed));
                } catch (Exception e) {
                    if (e instanceof StorageException) out.println("SYNC_ERROR " + ((StorageException) e).getKind().name() + " " + enc(String.valueOf(e.getMessage())));
                    else throw e;
                }
                return true;
            }
            default: out.println("UNKNOWN_COMMAND " + p[0]); return true;
        }
    }

    static void deleteTree(File f) {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    static void walk(File dir, String prefix, List<String> lines) throws Exception {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File k : kids) {
            String rel = prefix.isEmpty() ? k.getName() : prefix + "/" + k.getName();
            if (prefix.isEmpty() && k.getName().equals(".uv-partial")) continue;
            if (k.isDirectory()) { lines.add("CSDIR " + enc(rel)); walk(k, rel, lines); }
            else { byte[] d = Files.readAllBytes(k.toPath()); lines.add("CSFILE " + enc(rel) + " " + d.length + " " + sha(d)); }
        }
    }

    static boolean rpc(String[] p) throws Exception {
        if (client == null) { out.println("RPC_ERROR OFFLINE not-connected"); return true; }
        int type = Integer.parseInt(p[1]);
        Map<String, String> fields = new LinkedHashMap<>();
        if (!p[2].equals("-")) for (String kv : p[2].split("&")) { int i = kv.indexOf('='); fields.put(dec(kv.substring(0, i)), dec(kv.substring(i + 1))); }
        byte[] body = p[3].equals("-") ? new byte[0] : unhex(p[3]);
        try {
            Frame r = client.call(type, fields, body, 30_000L);
            if (Arrays.asList(Rpc.LIST_R, Rpc.STAT_R, Rpc.SEARCH_R, Rpc.MKDIR_R, Rpc.RENAME_R, Rpc.MOVE_R, Rpc.PUT_R).contains(r.getType()) && r.getBody().length > 0) {
                for (RemoteEntry e : EntryCodec.INSTANCE.decode(r.getBody()))
                    out.println("ENTRY " + enc(e.getName()) + " " + (e.isDirectory() ? 1 : 0) + " " + e.getSize() + " " + e.getModifiedAt() + " " + (e.getHidden() ? 1 : 0) + " " + enc(e.getPath()));
            }
            StringBuilder f = new StringBuilder();
            for (Map.Entry<String, String> kv : r.getFields().entrySet()) { if (f.length() > 0) f.append('&'); f.append(enc(kv.getKey())).append('=').append(enc(kv.getValue())); }
            out.println("RESULT " + r.getType() + " " + (f.length() == 0 ? "-" : f) + " " + r.getBody().length + " " + sha(r.getBody()));
        } catch (Exception e) {
            if (e instanceof StorageException) out.println("RPC_ERROR " + ((StorageException) e).getKind().name() + " " + enc(String.valueOf(e.getMessage())));
            else out.println("RPC_ERROR OTHER " + enc(e.getClass().getSimpleName() + ": " + e.getMessage()));
        }
        return true;
    }
}
