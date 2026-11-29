package com.doubledimple.ociserver.service.nginx;

import com.doubledimple.dao.entity.NginxStream;
import com.doubledimple.dao.entity.ProxyConfig;
import com.doubledimple.dao.repository.NginxStreamRepository;
import com.doubledimple.dao.repository.ProxyConfigRepository;
import com.doubledimple.ociserver.pojo.request.nginx.StreamInput;
import com.doubledimple.ociserver.service.nginx.model.StreamView;
import com.doubledimple.ociserver.service.nginx.model.UpstreamServer;
import com.doubledimple.ociserver.service.nginx.render.StreamSpec;
import com.doubledimple.ociserver.service.nginx.runtime.RuntimeStatus;
import com.doubledimple.ociserver.service.nginx.support.NetProbe;
import com.doubledimple.ociserver.service.nginx.support.NginxJson;
import com.doubledimple.ociserver.service.nginx.support.NginxTimes;
import com.doubledimple.ociserver.service.nginx.support.NginxValidation;
import com.fasterxml.jackson.core.type.TypeReference;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.annotation.Resource;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Nginx Stream（TCP/UDP 四层端口转发）服务（契约 §9.4）
 */
@Slf4j
@Service
public class NginxStreamService {

    private static final Set<String> PROTOCOLS = new HashSet<String>(Arrays.asList("TCP", "UDP", "TCP_UDP"));
    private static final Set<String> METHODS = new HashSet<String>(Arrays.asList("ROUND_ROBIN", "LEAST_CONN", "IP_HASH"));

    @Resource
    private NginxStreamRepository streamRepository;

    @Resource
    private ProxyConfigRepository proxyConfigRepository;

    @Resource
    private NginxManager nginxManager;

    public List<StreamView> listStreams() {
        List<NginxStream> all = streamRepository.findAll();
        Collections.sort(all, new Comparator<NginxStream>() {
            @Override
            public int compare(NginxStream a, NginxStream b) {
                return Long.compare(b.getId() != null ? b.getId() : 0L, a.getId() != null ? a.getId() : 0L);
            }
        });
        List<StreamView> out = new ArrayList<StreamView>();
        for (NginxStream s : all) {
            out.add(toView(s));
        }
        return out;
    }

    @Transactional
    public StreamView createStream(StreamInput input) {
        ensureStreamSupportedIfEnabled(input == null || !Boolean.FALSE.equals(input.getEnabled()));
        NginxStream entity = new NginxStream();
        applyAndValidate(entity, input, null);
        entity = streamRepository.saveAndFlush(entity);
        nginxManager.apply("新建 Stream 规则: " + entity.getName() + " (:" + entity.getListenPort() + ")");
        return toView(streamRepository.findById(entity.getId()).orElse(entity));
    }

    @Transactional
    public StreamView updateStream(Long id, StreamInput input) {
        NginxStream entity = streamRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Stream 规则不存在: " + id));
        boolean willEnable = input != null && (input.getEnabled() == null ? Boolean.TRUE.equals(entity.getEnabled()) : input.getEnabled());
        ensureStreamSupportedIfEnabled(willEnable);
        applyAndValidate(entity, input, id);
        entity = streamRepository.saveAndFlush(entity);
        nginxManager.apply("更新 Stream 规则: " + entity.getName() + " (:" + entity.getListenPort() + ")");
        return toView(streamRepository.findById(entity.getId()).orElse(entity));
    }

    @Transactional
    public void deleteStream(Long id) {
        NginxStream entity = streamRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Stream 规则不存在: " + id));
        String label = entity.getName() + " (:" + entity.getListenPort() + ")";
        streamRepository.delete(entity);
        streamRepository.flush();
        nginxManager.apply("删除 Stream 规则: " + label);
    }

    @Transactional
    public StreamView toggleStream(Long id, boolean enabled) {
        NginxStream entity = streamRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Stream 规则不存在: " + id));
        if (enabled) {
            ensureStreamSupportedIfEnabled(true);
            checkPortConflicts(id, entity.getListenPort(), entity.getProtocol());
        }
        entity.setEnabled(enabled);
        entity.setStatus(enabled ? "PENDING" : "DISABLED");
        entity = streamRepository.saveAndFlush(entity);
        nginxManager.apply((enabled ? "启用" : "停用") + " Stream 规则: " + entity.getName());
        return toView(streamRepository.findById(entity.getId()).orElse(entity));
    }

    public Map<String, Object> probeStream(Long id) {
        NginxStream entity = streamRepository.findById(id)
                .orElseThrow(() -> new IllegalArgumentException("Stream 规则不存在: " + id));
        List<UpstreamServer> servers = NginxJson.readList(entity.getServers(), new TypeReference<List<UpstreamServer>>() {
        });
        boolean udpOnly = StreamSpec.UDP.equalsIgnoreCase(entity.getProtocol());

        List<Map<String, Object>> results = new ArrayList<Map<String, Object>>();
        for (UpstreamServer s : servers) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("address", s.getAddress());
            if (udpOnly) {
                item.put("reachable", null);
                item.put("latencyMs", null);
                item.put("error", "UDP 协议不支持主动连通性探测");
            } else {
                String[] hp = splitHostPort(s.getAddress());
                if (hp == null) {
                    item.put("reachable", false);
                    item.put("latencyMs", null);
                    item.put("error", "后端地址格式不正确");
                } else {
                    Map<String, Object> probe = NetProbe.tcp(hp[0], Integer.parseInt(hp[1]), 3000);
                    item.put("reachable", probe.get("reachable"));
                    item.put("latencyMs", probe.get("latencyMs"));
                    item.put("error", probe.get("error"));
                }
            }
            results.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("results", results);
        return out;
    }

    private void ensureStreamSupportedIfEnabled(boolean enabled) {
        if (!enabled) {
            return;
        }
        RuntimeStatus rt = nginxManager.getRuntimeStatus();
        if (rt.isInstalled() && !rt.isStreamSupported()) {
            // 若是宿主机且有管理权限，尝试自动安装动态 stream 模块
            if (rt.isCanManage() && nginxManager.getRuntime().ensureStreamModule(null)) {
                RuntimeStatus recheck = nginxManager.getRuntimeStatus();
                if (recheck.isStreamSupported()) {
                    return;
                }
            }
            String reason = rt.getStreamProblem() != null ? rt.getStreamProblem() : "当前 Nginx 不支持 stream 模块";
            throw new IllegalStateException(reason);
        }
    }

    private void applyAndValidate(NginxStream entity, StreamInput input, Long selfId) {
        NginxValidation.require(input != null, "Stream 参数不能为空");
        String name = input.getName() == null ? "" : input.getName().trim();
        NginxValidation.require(!name.isEmpty() && name.length() <= 100, "规则名称不能为空且不超过 100 字符");

        String protocol = (input.getProtocol() == null || input.getProtocol().trim().isEmpty())
                ? "TCP" : input.getProtocol().trim().toUpperCase(Locale.ROOT);
        NginxValidation.require(PROTOCOLS.contains(protocol), "协议必须为 TCP / UDP / TCP_UDP");

        NginxValidation.require(NginxValidation.isValidPort(input.getListenPort()), "监听端口必须在 1–65535 之间");

        String method = (input.getMethod() == null || input.getMethod().trim().isEmpty())
                ? "ROUND_ROBIN" : input.getMethod().trim().toUpperCase(Locale.ROOT);
        NginxValidation.require(METHODS.contains(method), "负载均衡算法必须为 ROUND_ROBIN / LEAST_CONN / IP_HASH");

        List<UpstreamServer> servers = validateServers(input.getServers());
        int connectTimeout = input.getConnectTimeout() != null ? input.getConnectTimeout() : 10;
        int proxyTimeout = input.getProxyTimeout() != null ? input.getProxyTimeout() : 600;
        NginxValidation.require(connectTimeout >= 1 && connectTimeout <= 3600, "连接超时必须在 1–3600 秒之间");
        NginxValidation.require(proxyTimeout >= 1 && proxyTimeout <= 86400, "转发超时必须在 1–86400 秒之间");

        List<String> ipAllow = NginxValidation.normalizeIpList(input.getIpAllow(), "IP 白名单");
        List<String> ipDeny = NginxValidation.normalizeIpList(input.getIpDeny(), "IP 黑名单");

        boolean enabled = input.getEnabled() != null ? input.getEnabled() : true;
        if (enabled) {
            checkPortConflicts(selfId, input.getListenPort(), protocol);
        }

        entity.setName(name);
        entity.setProtocol(protocol);
        entity.setListenPort(input.getListenPort());
        entity.setServers(NginxJson.write(servers));
        entity.setMethod(method);
        entity.setConnectTimeout(connectTimeout);
        entity.setProxyTimeout(proxyTimeout);
        entity.setIpAllow(NginxJson.writeListOrNull(ipAllow));
        entity.setIpDeny(NginxJson.writeListOrNull(ipDeny));
        entity.setEnabled(enabled);
        entity.setStatus(enabled ? "PENDING" : "DISABLED");
        entity.setRemark(input.getRemark());
    }

    public static List<UpstreamServer> validateServers(List<UpstreamServer> input) {
        NginxValidation.require(input != null && !input.isEmpty(), "至少需要配置 1 台后端服务器");
        List<UpstreamServer> out = new ArrayList<UpstreamServer>();
        for (UpstreamServer raw : input) {
            NginxValidation.require(raw != null && NginxValidation.isValidUpstreamAddress(raw.getAddress()),
                    "后端地址格式不正确（需为 host:port）: " + (raw == null ? "null" : raw.getAddress()));
            UpstreamServer s = new UpstreamServer();
            s.setAddress(raw.getAddress().trim());
            int weight = raw.getWeight() != null ? raw.getWeight() : 1;
            int maxFails = raw.getMaxFails() != null ? raw.getMaxFails() : 1;
            int failTimeout = raw.getFailTimeout() != null ? raw.getFailTimeout() : 10;
            NginxValidation.require(weight >= 1 && weight <= 1000, "权重必须在 1–1000 之间");
            NginxValidation.require(maxFails >= 0 && maxFails <= 100, "maxFails 必须在 0–100 之间");
            NginxValidation.require(failTimeout >= 1 && failTimeout <= 3600, "failTimeout 必须在 1–3600 秒之间");
            s.setWeight(weight);
            s.setMaxFails(maxFails);
            s.setFailTimeout(failTimeout);
            s.setBackup(raw.isBackup());
            s.setDown(raw.isDown());
            out.add(s);
        }
        return out;
    }

    public void checkPortConflicts(Long selfStreamId, int port, String protocol) {
        boolean usesTcp = !"UDP".equalsIgnoreCase(protocol);
        if (usesTcp) {
            for (ProxyConfig site : proxyConfigRepository.findAll()) {
                if (site.getConfigStatus() == ProxyConfig.ConfigStatus.DISABLED) {
                    continue;
                }
                int httpPort = site.getListenPort() != null ? site.getListenPort() : 80;
                int httpsPort = site.getHttpsPort() != null ? site.getHttpsPort() : 443;
                if (port == httpPort || (Boolean.TRUE.equals(site.getEnableSsl()) && port == httpsPort)) {
                    throw new IllegalArgumentException("端口 " + port + " 已被 HTTP/HTTPS 站点「" + site.getDomain() + "」占用");
                }
            }
        }
        for (NginxStream other : streamRepository.findAll()) {
            if (selfStreamId != null && selfStreamId.equals(other.getId())) {
                continue;
            }
            if (!Boolean.TRUE.equals(other.getEnabled())) {
                continue;
            }
            if (other.getListenPort() != null && other.getListenPort() == port
                    && protocolsOverlap(protocol, other.getProtocol())) {
                throw new IllegalArgumentException("端口 " + port + " (" + protocol + ") 与 Stream 规则「"
                        + other.getName() + "」冲突");
            }
        }
    }

    public static boolean protocolsOverlap(String a, String b) {
        String pa = a == null ? "TCP" : a.toUpperCase(Locale.ROOT);
        String pb = b == null ? "TCP" : b.toUpperCase(Locale.ROOT);
        if ("TCP_UDP".equals(pa) || "TCP_UDP".equals(pb)) {
            return true;
        }
        return pa.equals(pb);
    }

    private StreamView toView(NginxStream entity) {
        StreamView v = new StreamView();
        v.setId(entity.getId());
        v.setName(entity.getName());
        v.setProtocol(entity.getProtocol() != null ? entity.getProtocol() : "TCP");
        v.setListenPort(entity.getListenPort());
        v.setServers(NginxJson.readList(entity.getServers(), new TypeReference<List<UpstreamServer>>() {
        }));
        v.setMethod(entity.getMethod() != null ? entity.getMethod() : "ROUND_ROBIN");
        v.setConnectTimeout(entity.getConnectTimeout() != null ? entity.getConnectTimeout() : 10);
        v.setProxyTimeout(entity.getProxyTimeout() != null ? entity.getProxyTimeout() : 600);
        v.setIpAllow(NginxJson.readStrings(entity.getIpAllow()));
        v.setIpDeny(NginxJson.readStrings(entity.getIpDeny()));
        v.setEnabled(Boolean.TRUE.equals(entity.getEnabled()));
        v.setStatus(entity.getStatus() != null ? entity.getStatus() : (Boolean.TRUE.equals(entity.getEnabled()) ? "PENDING" : "DISABLED"));
        v.setRemark(entity.getRemark());
        v.setCreateTime(NginxTimes.format(entity.getCreateTime()));
        v.setUpdateTime(NginxTimes.format(entity.getUpdateTime()));
        return v;
    }

    public static String[] splitHostPort(String address) {
        if (address == null) {
            return null;
        }
        String s = address.trim();
        if (s.startsWith("[")) {
            int close = s.indexOf("]:");
            if (close < 0) {
                return null;
            }
            return new String[]{s.substring(1, close), s.substring(close + 2)};
        }
        int colon = s.lastIndexOf(':');
        if (colon <= 0 || colon >= s.length() - 1) {
            return null;
        }
        return new String[]{s.substring(0, colon), s.substring(colon + 1)};
    }
}
