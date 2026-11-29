package com.doubledimple.ociserver.vault;

import com.doubledimple.ocicommon.vault.VaultCrypto;
import com.doubledimple.ocicommon.vault.VaultKeyHolder;
import com.doubledimple.ocicommon.vault.VaultMeta;
import com.doubledimple.ociserver.config.security.ClientIpResolver;
import com.doubledimple.ociserver.config.security.IpWhitelistService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Cipher;
import javax.crypto.spec.OAEPParameterSpec;
import javax.crypto.spec.PSource;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.MGF1ParameterSpec;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;

/**
 * Lightweight pre-boot HTTP gate active ONLY while Data Vault is enabled and sealed.
 *
 * <p>Binds the configured server port before Spring Boot starts (so H2, JPA, Quartz, and all business
 * beans remain completely unmounted). Accepts Master Password or Recovery Key encrypted with an
 * ephemeral in-memory RSA-2048 keypair, unlocks the DEK strictly into RAM ({@link VaultKeyHolder}),
 * and then releases the port so the main Spring Boot application can start.</p>
 */
public final class VaultSealedGateServer {

    private static final Logger log = LoggerFactory.getLogger(VaultSealedGateServer.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final int MAX_BODY_BYTES = 16 * 1024;

    private final int port;
    private final KeyPair rsaKeyPair;
    private final String spkiPublicKeyBase64;
    private final String modulusHex;
    private final String exponentHex;
    private final CountDownLatch unlockedLatch = new CountDownLatch(1);
    private final ConcurrentHashMap<String, AttemptRecord> rateLimits = new ConcurrentHashMap<String, AttemptRecord>();
    private final ClientIpResolver clientIpResolver;
    private final IpWhitelistService.Snapshot ipWhitelistSnapshot;
    private final boolean ipWhitelistDisabled;

    private volatile HttpServer server;
    private volatile boolean unlocking;

    private static final class AttemptRecord {
        int failures;
        long lockedUntilMs;
    }

    public VaultSealedGateServer(int port) throws Exception {
        this(port, null, "", false);
    }

    public VaultSealedGateServer(int port, Path dataDir, String trustedProxies, boolean ipWhitelistDisabled) throws Exception {
        this.port = port;
        this.ipWhitelistDisabled = ipWhitelistDisabled;
        ClientIpResolver resolver;
        try {
            resolver = new ClientIpResolver(trustedProxies);
        } catch (IllegalArgumentException e) {
            log.warn("[VaultGate] 无效的 client-ip.trusted-proxies 配置，回退为直连解析: {}", e.getMessage());
            resolver = new ClientIpResolver("");
        }
        this.clientIpResolver = resolver;
        this.ipWhitelistSnapshot = IpWhitelistService.loadMirrorSnapshot(dataDir);
        KeyPairGenerator kpg = KeyPairGenerator.getInstance("RSA");
        kpg.initialize(2048);
        this.rsaKeyPair = kpg.generateKeyPair();
        RSAPublicKey pub = (RSAPublicKey) rsaKeyPair.getPublic();
        this.spkiPublicKeyBase64 = Base64.getEncoder().encodeToString(pub.getEncoded());
        this.modulusHex = toPositiveHex(pub.getModulus());
        this.exponentHex = toPositiveHex(pub.getPublicExponent());
    }

    public void startAndWaitUntilUnlocked() throws IOException, InterruptedException {
        HttpServer http = HttpServer.create(new InetSocketAddress(port), 32);
        http.setExecutor(Executors.newFixedThreadPool(4));
        http.createContext("/", new GateHandler());
        this.server = http;
        http.start();

        log.warn("\n==========================================================\n"
                + "  [DATA VAULT SEALED] 数据保险库已启用并处于锁定状态！\n"
                + "  数据库与敏感文件保持加密，业务服务与定时任务已暂停。\n"
                + "  请在浏览器访问 http://localhost:{} 输入主密钥解锁。\n"
                + "  (密钥仅驻留内存，绝不落盘；也可设置环境变量 OCI_VAULT_PASSWORD)\n"
                + "==========================================================", port);

        try {
            unlockedLatch.await();
            // Allow unlock HTTP response to flush cleanly before closing socket
            Thread.sleep(350L);
        } finally {
            stop();
        }
    }

    public void stop() {
        HttpServer http = this.server;
        this.server = null;
        if (http != null) {
            try {
                http.stop(1);
            } catch (Exception ignored) {
            }
        }
    }

    private final class GateHandler implements HttpHandler {
        @Override
        public void handle(HttpExchange exchange) throws IOException {
            String remoteIp = clientIp(exchange);
            if (!IpWhitelistService.isAllowedBySnapshot(ipWhitelistSnapshot, remoteIp, ipWhitelistDisabled)) {
                log.debug("[VaultGate][IpWhitelist] 静默断开未授权 IP 访问: ip={}", remoteIp);
                exchange.close();
                return;
            }
            String path = exchange.getRequestURI().getPath();
            String method = exchange.getRequestMethod();
            try {
                if ("/api/vault/status".equals(path)) {
                    handlePublicStatus(exchange);
                    return;
                }
                if ("/api/vault/gate/status".equals(path)) {
                    handleGateStatus(exchange);
                    return;
                }
                if ("/api/vault/gate/unlock".equals(path) && "POST".equalsIgnoreCase(method)) {
                    handleUnlock(exchange);
                    return;
                }
                if (path.startsWith("/api/") || path.startsWith("/perform_")
                        || path.startsWith("/tenants/") || path.startsWith("/oci/")
                        || path.startsWith("/boot/") || path.startsWith("/system/")) {
                    Map<String, Object> locked = new LinkedHashMap<String, Object>();
                    locked.put("code", 423);
                    locked.put("sealed", true);
                    locked.put("unlocking", unlocking);
                    locked.put("message", "数据保险库已锁定，请先输入主密钥解锁");
                    sendJson(exchange, 423, locked);
                    return;
                }
                // Any browser navigation path serves the self-contained unlock page
                sendHtml(exchange, 200, buildUnlockHtml());
            } catch (Exception e) {
                log.error("[VaultGate] 处理请求异常: {}", e.getMessage());
                Map<String, Object> err = new LinkedHashMap<String, Object>();
                err.put("success", false);
                err.put("message", "服务处理异常，请重试");
                sendJson(exchange, 500, err);
            }
        }
    }

    private void handlePublicStatus(HttpExchange exchange) throws IOException {
        VaultMeta meta = VaultKeyHolder.getActiveMeta();
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("enabled", true);
        body.put("sealed", !unlocking);
        body.put("unlocked", unlocking);
        body.put("h2Encrypted", meta != null && meta.isH2Encrypted());
        body.put("transitioning", unlocking);
        sendJson(exchange, 200, body);
    }

    private void handleGateStatus(HttpExchange exchange) throws IOException {
        String ip = clientIp(exchange);
        long retrySec = remainingLockSeconds(ip);
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("sealed", !unlocking);
        body.put("unlocking", unlocking);
        body.put("spkiPublicKey", spkiPublicKeyBase64);
        body.put("modulusHex", modulusHex);
        body.put("exponentHex", exponentHex);
        body.put("retryAfterSeconds", retrySec);
        sendJson(exchange, 200, body);
    }

    private void handleUnlock(HttpExchange exchange) throws IOException {
        String ip = clientIp(exchange);
        long retrySec = remainingLockSeconds(ip);
        if (retrySec > 0) {
            Map<String, Object> resp = new LinkedHashMap<String, Object>();
            resp.put("success", false);
            resp.put("retryAfterSeconds", retrySec);
            resp.put("message", "尝试次数过多，请 " + retrySec + " 秒后再试");
            sendJson(exchange, 429, resp);
            return;
        }
        if (unlocking) {
            Map<String, Object> resp = new LinkedHashMap<String, Object>();
            resp.put("success", true);
            resp.put("unlocking", true);
            resp.put("message", "保险库正在启动主服务，请稍候...");
            sendJson(exchange, 200, resp);
            return;
        }

        byte[] rawBody = readBoundedBody(exchange.getRequestBody());
        Map<String, Object> payload;
        try {
            payload = MAPPER.readValue(rawBody, new TypeReference<Map<String, Object>>() {
            });
        } catch (Exception e) {
            Map<String, Object> resp = new LinkedHashMap<String, Object>();
            resp.put("success", false);
            resp.put("message", "请求格式无效");
            sendJson(exchange, 400, resp);
            return;
        }

        char[] secret = extractSecret(payload);
        if (secret == null || secret.length == 0) {
            Map<String, Object> resp = new LinkedHashMap<String, Object>();
            resp.put("success", false);
            resp.put("message", "请输入主密钥或恢复密钥");
            sendJson(exchange, 400, resp);
            return;
        }

        boolean ok;
        try {
            ok = VaultKeyHolder.unlockWithSecret(secret, false);
        } finally {
            VaultCrypto.wipe(secret);
        }

        if (!ok) {
            long lockAfter = recordFailure(ip);
            Map<String, Object> resp = new LinkedHashMap<String, Object>();
            resp.put("success", false);
            resp.put("retryAfterSeconds", lockAfter);
            resp.put("message", lockAfter > 0
                    ? "主密钥不正确，已触发安全冷却，请 " + lockAfter + " 秒后再试"
                    : "主密钥或恢复密钥不正确，请核对后重试");
            sendJson(exchange, 401, resp);
            return;
        }

        rateLimits.remove(ip);
        unlocking = true;
        log.info("[VaultGate] 主密钥校验通过（仅加载到内存），正在移交端口并启动主服务...");
        Map<String, Object> resp = new LinkedHashMap<String, Object>();
        resp.put("success", true);
        resp.put("unlocking", true);
        resp.put("usedRecoveryKey", VaultKeyHolder.isUnlockedWithRecovery());
        resp.put("message", "解锁成功，正在启动控制台服务...");
        sendJson(exchange, 200, resp);
        unlockedLatch.countDown();
    }

    private char[] extractSecret(Map<String, Object> payload) {
        Object encObj = payload.get("encryptedSecret");
        Object algObj = payload.get("alg");
        if (encObj instanceof String && !((String) encObj).trim().isEmpty()) {
            String enc = ((String) encObj).trim();
            String alg = algObj instanceof String ? ((String) algObj).trim() : "";
            byte[] decrypted = null;
            try {
                PrivateKey priv = rsaKeyPair.getPrivate();
                if ("RSA-OAEP-256".equalsIgnoreCase(alg)) {
                    byte[] ct = Base64.getDecoder().decode(enc);
                    Cipher cipher = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding");
                    cipher.init(Cipher.DECRYPT_MODE, priv,
                            new OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT));
                    decrypted = cipher.doFinal(ct);
                } else {
                    // Hex or Base64 PKCS#1 v1.5 ciphertext
                    byte[] ct = "RSA-PKCS1-HEX".equalsIgnoreCase(alg) ? hexToBytes(enc) : Base64.getDecoder().decode(enc);
                    Cipher cipher = Cipher.getInstance("RSA/ECB/PKCS1Padding");
                    cipher.init(Cipher.DECRYPT_MODE, priv);
                    decrypted = cipher.doFinal(ct);
                }
                return new String(decrypted, StandardCharsets.UTF_8).toCharArray();
            } catch (Exception e) {
                log.warn("[VaultGate] RSA 解密失败 ({}): {}", alg, e.getMessage());
                return null;
            } finally {
                VaultCrypto.wipe(decrypted);
            }
        }
        // Fallback when client sent plain JSON over local/TLS channel
        Object rawObj = payload.get("secret");
        if (rawObj instanceof String) {
            return ((String) rawObj).toCharArray();
        }
        return null;
    }

    private long remainingLockSeconds(String ip) {
        AttemptRecord rec = rateLimits.get(ip);
        if (rec == null) {
            return 0L;
        }
        long remain = rec.lockedUntilMs - System.currentTimeMillis();
        return remain > 0 ? (remain + 999L) / 1000L : 0L;
    }

    private long recordFailure(String ip) {
        AttemptRecord rec = rateLimits.computeIfAbsent(ip, k -> new AttemptRecord());
        synchronized (rec) {
            rec.failures++;
            if (rec.failures >= 10) {
                rec.lockedUntilMs = System.currentTimeMillis() + 300_000L;
                return 300L;
            }
            if (rec.failures >= 5) {
                rec.lockedUntilMs = System.currentTimeMillis() + 60_000L;
                return 60L;
            }
            return 0L;
        }
    }

    private String clientIp(HttpExchange exchange) {
        InetSocketAddress remote = exchange.getRemoteAddress();
        if (remote == null || remote.getAddress() == null) {
            return "unknown";
        }
        String rawRemote = remote.getAddress().getHostAddress();
        return clientIpResolver.resolve(rawRemote, exchange.getRequestHeaders().get("X-Forwarded-For"));
    }

    private static byte[] readBoundedBody(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[1024];
        int n;
        while ((n = in.read(buf)) != -1) {
            if (out.size() + n > MAX_BODY_BYTES) {
                throw new IOException("Request body too large");
            }
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    private static void sendJson(HttpExchange exchange, int status, Map<String, Object> body) throws IOException {
        byte[] bytes = MAPPER.writeValueAsBytes(body);
        Headers h = exchange.getResponseHeaders();
        h.set("Content-Type", "application/json; charset=utf-8");
        h.set("Cache-Control", "no-store");
        h.set("X-Frame-Options", "DENY");
        h.set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static void sendHtml(HttpExchange exchange, int status, String html) throws IOException {
        byte[] bytes = html.getBytes(StandardCharsets.UTF_8);
        Headers h = exchange.getResponseHeaders();
        h.set("Content-Type", "text/html; charset=utf-8");
        h.set("Cache-Control", "no-store");
        h.set("X-Frame-Options", "DENY");
        h.set("X-Content-Type-Options", "nosniff");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static String toPositiveHex(BigInteger value) {
        String hex = value.toString(16);
        return (hex.length() % 2 == 1) ? "0" + hex : hex;
    }

    private static byte[] hexToBytes(String hex) {
        String clean = hex.trim();
        if (clean.length() % 2 == 1) {
            clean = "0" + clean;
        }
        int len = clean.length() / 2;
        byte[] out = new byte[len];
        for (int i = 0; i < len; i++) {
            out[i] = (byte) Integer.parseInt(clean.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private String buildUnlockHtml() {
        return "<!DOCTYPE html>\n"
                + "<html lang=\"zh-CN\">\n"
                + "<head>\n"
                + "<meta charset=\"UTF-8\"/>\n"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"/>\n"
                + "<title>数据保险库已锁定 · OCI-START</title>\n"
                + "<style>\n"
                + ":root{--bg:#f4f2ee;--card:#ffffff;--border:#e2ddd5;--text:#181614;--muted:#66615a;--accent:#00688c;--accent-h:#005471;--btn:#312d2a;--btn-h:#1d1a18;--danger:#c43625;--ok:#1a7f37;--input:#ffffff;}\n"
                + "@media(prefers-color-scheme:dark){:root{--bg:#161513;--card:#201e1c;--border:#34302c;--text:#f5f4f2;--muted:#a8a29a;--accent:#4db3d4;--accent-h:#6ac4e2;--btn:#e8e4de;--btn-h:#ffffff;--danger:#f87171;--ok:#4ade80;--input:#161513;}}\n"
                + "*{box-sizing:border-box}body{margin:0;min-height:100vh;display:grid;place-items:center;padding:20px;background:var(--bg);color:var(--text);font-family:-apple-system,BlinkMacSystemFont,'Segoe UI',Roboto,'PingFang SC','Microsoft YaHei',sans-serif}\n"
                + ".card{width:100%;max-width:440px;background:var(--card);border:1px solid var(--border);border-radius:10px;padding:30px 28px;box-shadow:0 14px 36px rgba(0,0,0,.08)}\n"
                + ".badge{display:inline-flex;align-items:center;gap:6px;padding:4px 10px;border-radius:999px;font-size:12px;font-weight:600;background:rgba(0,104,140,.1);color:var(--accent);margin-bottom:14px}\n"
                + ".dot{width:7px;height:7px;border-radius:50%;background:currentColor}\n"
                + "h1{margin:0 0 8px;font-size:21px;font-weight:700;letter-spacing:-.2px}\n"
                + ".sub{margin:0 0 22px;font-size:13.5px;line-height:1.6;color:var(--muted)}\n"
                + "label{display:block;font-size:13px;font-weight:600;margin-bottom:7px}\n"
                + ".input-wrap{position:relative;margin-bottom:14px}\n"
                + "input{width:100%;height:42px;padding:0 42px 0 13px;border:1px solid var(--border);border-radius:6px;background:var(--input);color:var(--text);font-size:14px;outline:none}\n"
                + "input:focus{border-color:var(--accent)}\n"
                + ".eye{position:absolute;right:8px;top:50%;transform:translateY(-50%);border:0;background:transparent;color:var(--muted);cursor:pointer;padding:4px 6px;font-size:12px}\n"
                + "button.primary{width:100%;height:42px;border:0;border-radius:6px;background:var(--btn);color:var(--card);font-size:14px;font-weight:600;cursor:pointer;transition:background .15s}\n"
                + "button.primary:hover:not(:disabled){background:var(--btn-h)}\n"
                + "button.primary:disabled{opacity:.55;cursor:not-allowed}\n"
                + ".msg{margin-top:14px;font-size:13px;line-height:1.5;padding:10px 12px;border-radius:6px;display:none}\n"
                + ".msg.err{display:block;background:rgba(196,54,37,.1);color:var(--danger);border:1px solid rgba(196,54,37,.25)}\n"
                + ".msg.ok{display:block;background:rgba(26,127,55,.1);color:var(--ok);border:1px solid rgba(26,127,55,.25)}\n"
                + ".foot{margin-top:20px;padding-top:14px;border-top:1px solid var(--border);font-size:12px;color:var(--muted);line-height:1.6}\n"
                + "</style>\n"
                + "</head>\n"
                + "<body>\n"
                + "<main class=\"card\">\n"
                + "  <div class=\"badge\"><span class=\"dot\"></span><span>OCI-START · 数据保险库</span></div>\n"
                + "  <h1>数据保险库已锁定</h1>\n"
                + "  <p class=\"sub\">服务已重启，当前数据处于加密锁定状态。请输入主密钥（或恢复密钥）解锁后启动控制台。</p>\n"
                + "  <form id=\"f\">\n"
                + "    <label for=\"s\">主密钥 / 恢复密钥</label>\n"
                + "    <div class=\"input-wrap\">\n"
                + "      <input id=\"s\" type=\"password\" autocomplete=\"off\" placeholder=\"输入主密钥或恢复密钥\" autofocus required/>\n"
                + "      <button type=\"button\" class=\"eye\" id=\"t\">显示</button>\n"
                + "    </div>\n"
                + "    <button type=\"submit\" class=\"primary\" id=\"b\">解锁并启动控制台</button>\n"
                + "  </form>\n"
                + "  <div id=\"m\" class=\"msg\"></div>\n"
                + "  <div class=\"foot\">主密钥仅在运行内存中生效，不会保存到磁盘或日志中。</div>\n"
                + "</main>\n"
                + "<script>\n"
                + "const f=document.getElementById('f'),s=document.getElementById('s'),b=document.getElementById('b'),m=document.getElementById('m'),t=document.getElementById('t');\n"
                + "let gateKey=null;\n"
                + "t.onclick=()=>{const p=s.type==='password';s.type=p?'text':'password';t.textContent=p?'隐藏':'显示';};\n"
                + "function show(txt,ok){m.className='msg '+(ok?'ok':'err');m.textContent=txt;}\n"
                + "async function loadGate(){const r=await fetch('/api/vault/gate/status',{cache:'no-store'});gateKey=await r.json();if(gateKey.unlocking){pollReady();}}\n"
                + "function b64ToBuf(b64){const bin=atob(b64),a=new Uint8Array(bin.length);for(let i=0;i<bin.length;i++)a[i]=bin.charCodeAt(i);return a.buffer;}\n"
                + "function bufToB64(buf){let str='';const a=new Uint8Array(buf);for(let i=0;i<a.length;i++)str+=String.fromCharCode(a[i]);return btoa(str);}\n"
                + "function modPow(base,exp,mod){let r=1n;base%=mod;while(exp>0n){if(exp&1n)r=(r*base)%mod;exp>>=1n;base=(base*base)%mod;}return r;}\n"
                + "function rsaPkcs1Hex(text,modHex,expHex){\n"
                + "  const bytes=new TextEncoder().encode(text);const k=modHex.length/2;\n"
                + "  if(bytes.length>k-11)throw new Error('secret too long');\n"
                + "  const padLen=k-bytes.length-3;const em=new Uint8Array(k);em[0]=0;em[1]=2;\n"
                + "  const rnd=new Uint8Array(padLen);if(window.crypto&&crypto.getRandomValues)crypto.getRandomValues(rnd);\n"
                + "  for(let i=0;i<padLen;i++){let v=rnd[i]||Math.floor(Math.random()*255);if(v===0)v=1;em[2+i]=v;}\n"
                + "  em[2+padLen]=0;em.set(bytes,3+padLen);\n"
                + "  let hex='';for(let i=0;i<em.length;i++)hex+=em[i].toString(16).padStart(2,'0');\n"
                + "  const c=modPow(BigInt('0x'+hex),BigInt('0x'+expHex),BigInt('0x'+modHex));\n"
                + "  return c.toString(16).padStart(k*2,'0');\n"
                + "}\n"
                + "async function encryptSecret(val){\n"
                + "  if(!gateKey)await loadGate();\n"
                + "  if(window.crypto&&crypto.subtle&&gateKey.spkiPublicKey){\n"
                + "    const key=await crypto.subtle.importKey('spki',b64ToBuf(gateKey.spkiPublicKey),{name:'RSA-OAEP',hash:'SHA-256'},false,['encrypt']);\n"
                + "    const enc=await crypto.subtle.encrypt({name:'RSA-OAEP'},key,new TextEncoder().encode(val));\n"
                + "    return {encryptedSecret:bufToB64(enc),alg:'RSA-OAEP-256'};\n"
                + "  }\n"
                + "  if(typeof BigInt==='function'&&gateKey.modulusHex&&gateKey.exponentHex){\n"
                + "    return {encryptedSecret:rsaPkcs1Hex(val,gateKey.modulusHex,gateKey.exponentHex),alg:'RSA-PKCS1-HEX'};\n"
                + "  }\n"
                + "  return {secret:val};\n"
                + "}\n"
                + "async function pollReady(){\n"
                + "  b.disabled=true;b.textContent='正在启动主服务...';\n"
                + "  show('密钥校验通过，正在挂载加密数据库并启动主控制台，请稍候...',true);\n"
                + "  for(let i=0;i<90;i++){\n"
                + "    await new Promise(r=>setTimeout(r,900));\n"
                + "    try{const r=await fetch('/api/vault/status',{cache:'no-store'});if(r.ok){const d=await r.json();if(!d.sealed&&!d.transitioning){window.location.replace('/login');return;}}}catch(e){}\n"
                + "  }\n"
                + "  show('主服务启动时间较长，请手动刷新页面检查。',false);b.disabled=false;b.textContent='解锁并启动控制台';\n"
                + "}\n"
                + "f.onsubmit=async(e)=>{\n"
                + "  e.preventDefault();const v=s.value;if(!v)return;\n"
                + "  b.disabled=true;b.textContent='校验中...';m.className='msg';\n"
                + "  try{\n"
                + "    const payload=await encryptSecret(v);\n"
                + "    const r=await fetch('/api/vault/gate/unlock',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify(payload)});\n"
                + "    const d=await r.json();\n"
                + "    if(r.ok&&d.success){s.value='';pollReady();return;}\n"
                + "    show(d.message||'主密钥不正确',false);\n"
                + "  }catch(err){show('请求失败，请检查网络连接后重试',false);}\n"
                + "  b.disabled=false;b.textContent='解锁并启动控制台';\n"
                + "};\n"
                + "loadGate().catch(()=>{});\n"
                + "</script>\n"
                + "</body>\n"
                + "</html>";
    }
}
