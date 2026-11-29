package com.doubledimple.ociserver.controller;

import com.doubledimple.ocicommon.utils.RsaUtils;
import com.doubledimple.ociserver.vault.VaultService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpSession;
import java.security.KeyPair;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * REST endpoints for Data Vault public health check and authenticated settings management.
 */
@Slf4j
@RestController
public class VaultController {

    private static final String SESSION_VAULT_RSA_PUB = "VAULT_SETTINGS_RSA_PUB";
    private static final String SESSION_VAULT_RSA_PRIV = "VAULT_SETTINGS_RSA_PRIV";

    @Autowired
    private VaultService vaultService;

    /** Public status endpoint (whitelisted in SaTokenConfig) used by Sealed Gate &amp; Settings UI reload polling. */
    @GetMapping("/api/vault/status")
    public ResponseEntity<Map<String, Object>> publicStatus() {
        return ResponseEntity.ok(vaultService.getPublicStatus());
    }

    /** Authenticated detailed status for the Security Settings -> Data Vault panel. */
    @GetMapping("/api/settings/vault/status")
    public ResponseEntity<Map<String, Object>> detailedStatus(HttpSession session) {
        String pubKey = ensureSessionRsaPublicKey(session);
        return ResponseEntity.ok(vaultService.getDetailedStatus(pubKey));
    }

    @PostMapping("/api/settings/vault/enable")
    public ResponseEntity<Map<String, Object>> enable(
            @RequestBody(required = false) Map<String, Object> body,
            HttpSession session) {
        try {
            String masterPassword = resolveSecretField(body, "encryptedMasterPassword", "masterPassword", session);
            return ResponseEntity.ok(vaultService.enableVault(masterPassword));
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        } catch (IllegalStateException e) {
            return conflict(e.getMessage());
        } catch (Exception e) {
            log.error("[Vault] 开启数据保险库加密失败: {}", e.getMessage(), e);
            return serverError("开启加密失败: " + e.getMessage());
        }
    }

    @PostMapping("/api/settings/vault/disable")
    public ResponseEntity<Map<String, Object>> disable(
            @RequestBody(required = false) Map<String, Object> body,
            HttpSession session) {
        try {
            String currentSecret = resolveSecretField(body, "encryptedCurrentSecret", "currentSecret", session);
            return ResponseEntity.ok(vaultService.disableVault(currentSecret));
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        } catch (IllegalStateException e) {
            return conflict(e.getMessage());
        } catch (Exception e) {
            log.error("[Vault] 关闭数据保险库加密失败: {}", e.getMessage(), e);
            return serverError("关闭加密失败: " + e.getMessage());
        }
    }

    @PostMapping("/api/settings/vault/rotate-password")
    public ResponseEntity<Map<String, Object>> rotatePassword(
            @RequestBody(required = false) Map<String, Object> body,
            HttpSession session) {
        try {
            String currentSecret = resolveSecretField(body, "encryptedCurrentSecret", "currentSecret", session);
            String newPassword = resolveSecretField(body, "encryptedNewMasterPassword", "newMasterPassword", session);
            return ResponseEntity.ok(vaultService.rotatePassword(currentSecret, newPassword));
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        } catch (IllegalStateException e) {
            return conflict(e.getMessage());
        } catch (Exception e) {
            log.error("[Vault] 更换数据保险库主密钥失败: {}", e.getMessage(), e);
            return serverError("更换主密钥失败: " + e.getMessage());
        }
    }

    @PostMapping("/api/settings/vault/seal")
    public ResponseEntity<Map<String, Object>> sealNow() {
        try {
            return ResponseEntity.ok(vaultService.sealNow());
        } catch (IllegalStateException e) {
            return conflict(e.getMessage());
        } catch (Exception e) {
            log.error("[Vault] 手动上锁失败: {}", e.getMessage(), e);
            return serverError("上锁失败: " + e.getMessage());
        }
    }

    @PostMapping("/api/settings/vault/encrypt-pending")
    public ResponseEntity<Map<String, Object>> encryptPending() {
        try {
            return ResponseEntity.ok(vaultService.encryptPendingFiles());
        } catch (IllegalStateException e) {
            return conflict(e.getMessage());
        } catch (Exception e) {
            log.error("[Vault] 补全加密失败: {}", e.getMessage(), e);
            return serverError("补全加密失败: " + e.getMessage());
        }
    }

    private String ensureSessionRsaPublicKey(HttpSession session) {
        if (session == null) {
            return null;
        }
        Object existingPub = session.getAttribute(SESSION_VAULT_RSA_PUB);
        Object existingPriv = session.getAttribute(SESSION_VAULT_RSA_PRIV);
        if (existingPub instanceof String && existingPriv instanceof String) {
            return (String) existingPub;
        }
        try {
            KeyPair kp = RsaUtils.generateKeyPair();
            String pub = RsaUtils.getPublicKeyString(kp);
            String priv = RsaUtils.getPrivateKeyString(kp);
            session.setAttribute(SESSION_VAULT_RSA_PUB, pub);
            session.setAttribute(SESSION_VAULT_RSA_PRIV, priv);
            return pub;
        } catch (Exception e) {
            log.warn("[Vault] 生成会话 RSA 密钥对失败: {}", e.getMessage());
            return null;
        }
    }

    private String resolveSecretField(
            Map<String, Object> body,
            String encryptedKey,
            String plainKey,
            HttpSession session) {
        if (body == null) {
            return null;
        }
        Object encVal = body.get(encryptedKey);
        if (encVal instanceof String && !((String) encVal).trim().isEmpty()) {
            Object privObj = session != null ? session.getAttribute(SESSION_VAULT_RSA_PRIV) : null;
            if (!(privObj instanceof String)) {
                throw new IllegalArgumentException("加密会话已过期，请刷新页面后重试");
            }
            try {
                return RsaUtils.decrypt(((String) encVal).trim(), (String) privObj);
            } catch (Exception e) {
                throw new IllegalArgumentException("主密钥密文解析失败，请刷新页面后重试");
            }
        }
        Object plainVal = body.get(plainKey);
        return plainVal instanceof String ? (String) plainVal : null;
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String msg) {
        return errorResponse(400, msg);
    }

    private static ResponseEntity<Map<String, Object>> conflict(String msg) {
        return errorResponse(409, msg);
    }

    private static ResponseEntity<Map<String, Object>> serverError(String msg) {
        return errorResponse(500, msg);
    }

    private static ResponseEntity<Map<String, Object>> errorResponse(int status, String msg) {
        Map<String, Object> body = new LinkedHashMap<String, Object>();
        body.put("success", false);
        body.put("message", msg);
        return ResponseEntity.status(status).body(body);
    }
}
