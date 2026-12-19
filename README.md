<div align="center">

# OCI-Start

**通过 Web 面板调用 Oracle Cloud API，创建、管理和监控云实例。**

[![Stars](https://img.shields.io/github/stars/doubleDimple/oci-start?style=flat-square&logo=github&color=yellow)](https://github.com/doubleDimple/oci-start/stargazers)
[![License](https://img.shields.io/github/license/doubleDimple/oci-start?style=flat-square&color=blue)](LICENSE)
[![Issues](https://img.shields.io/github/issues/doubleDimple/oci-start?style=flat-square&color=orange)](https://github.com/doubleDimple/oci-start/issues)
[![Java](https://img.shields.io/badge/Java-8+-ED8B00?style=flat-square&logo=java&logoColor=white)](https://www.java.com)
[![Docker](https://img.shields.io/badge/Docker-Ready-2496ED?style=flat-square&logo=docker&logoColor=white)](https://www.docker.com)

**简体中文** · [English](./README.en.md)

[功能特性](#功能特性) · [快速开始](#快速开始) · [配置](#配置) · [截图](#截图) · [赞助商](#赞助商)

</div>

> [!IMPORTANT]
> 本项目开源供学习与研究使用。严禁修改代码后诱导他人部署，以窃取账号凭据。

## 功能特性

| 模块 | 支持的操作 |
| --- | --- |
| 实例管理 | 通过多个 API 并发创建实例，启动、停止、同步或终止实例，实时查看流量，一键进入救援模式 |
| 网络与存储 | 创建附属 VNIC，修改引导卷名称及 VPU，切换 IPv4 / IPv6，自动检测 IP 质量并切换 IP |
| 账户与安全 | 管理多租户 API，订阅和切换区域，可视化管理安全规则，查询和添加管理员 |
| 面板与通知 | 通过 Web 面板操作。API 私钥仅保存在本地 H2 数据库。Telegram 机器人仅推送抢机通知，不留存账号数据 |

## 快速开始

### 环境要求

| 组件 | 要求 |
| --- | --- |
| 操作系统 | Linux，推荐 Debian 或 Ubuntu（亦支持 CentOS / RHEL 等系统） |
| 权限 | 使用部署脚本需要 `root` 权限 |
| Java | JDK 8 或更高版本（`oci-start.sh` 会自动检测并安装） |
| Docker | 容器部署需要（Debian / Ubuntu 下 `docker.sh` 会自动安装） |

如需在 Debian 或 Ubuntu 上提前手动安装 JDK：

```bash
sudo apt update
sudo apt install default-jdk
```

### 部署

在服务器的 `root` Shell 中任选一种方式部署。

> [!TIP]
> - **端口规则**：两个脚本在不指定 `-p` 时，会在 `3001–9855` 之间随机生成一个空闲端口，启动后会自动输出 `http://<公网 IP>:<端口>`。如需固定端口（例如配合反代或防火墙），可传入 `-p <端口>`（或 `--port <端口>`）；**请避免使用 `8080`、`8888`、`3000` 等大众熟知端口**以降低被公网扫描的风险。后续 `restart` / `update` 会自动沿用上次端口，也可加 `-p` 切换新端口。
> - **全局命令**：首次运行后，脚本会自动创建全局命令软链接 `oci-start`（脚本部署）或 `oci-start-docker`（Docker 部署），之后在任意目录都可直接管理服务。

#### 脚本部署（推荐）

首次启动时会自动检查并安装 Java、websockify 及下载工具（`jq`、`aria2`），支持多线程加速下载与国内网络自动加速，应用 JAR 默认安装在 `/root/oci-start/oci-start-release.jar`。

```bash
mkdir -p /root/oci-start && cd /root/oci-start
wget -O oci-start.sh https://raw.githubusercontent.com/doubleDimple/shell-tools/master/oci-start.sh
chmod +x oci-start.sh
./oci-start.sh start             # 不指定端口则在 3001-9855 随机生成
# ./oci-start.sh start -p 18423  # 或通过 -p 指定冷门固定端口
```

<details>
<summary>服务管理命令（首次运行后可直接用 <code>oci-start</code> 代替 <code>./oci-start.sh</code>）</summary>

| 操作 | 命令 | 说明 |
| --- | --- | --- |
| 启动（随机端口） | `oci-start start` | 未传 `-p` 时自动在 `3001–9855` 中随机选口 |
| 指定端口启动 | `oci-start start -p 18423` | 端口范围 `1–65535`（避免常见熟知端口），亦支持 `--port` |
| 停止 | `oci-start stop` | 停止应用进程 |
| 重启 | `oci-start restart [-p <端口>]` | 默认沿用上次端口，传 `-p` 可更换端口 |
| 查看状态 | `oci-start status` | 查看运行状态与监听端口 |
| 升级 | `oci-start update [-p <端口>]` | 拉取最新 Release，自动备份并在启动失败时回滚 |
| 卸载 | `oci-start uninstall` | 删除应用与软链接（保留 Java 和 websockify） |

</details>

#### Docker 部署

脚本会自动检查并安装 Docker（Debian / Ubuntu）和 websockify，拉取 `lovele/oci-start:latest` 并以 `--network host` 模式运行，在脚本所在目录自动持久化 `data/` 和 `logs/`（可通过环境变量 `OCI_APP_DIR` 指定数据目录）。

```bash
mkdir -p oci-start-docker && cd oci-start-docker
wget -O docker.sh https://raw.githubusercontent.com/doubleDimple/shell-tools/master/docker.sh
chmod +x docker.sh
./docker.sh install             # 不指定端口则在 3001-9855 随机生成
# ./docker.sh install -p 18423  # 或通过 -p 指定冷门固定端口
```

<details>
<summary>容器管理命令（首次运行后可直接用 <code>oci-start-docker</code> 代替 <code>./docker.sh</code>）</summary>

| 操作 | 命令 | 说明 |
| --- | --- | --- |
| 安装并启动 | `oci-start-docker install [-p <端口>]` | 未传 `-p` 时随机生成 `3001–9855` 端口（兼容 `start`） |
| 重启 | `oci-start-docker restart [-p <端口>]` | 默认沿用上次端口，传 `-p` 可重建并切换端口 |
| 升级 | `oci-start-docker update [-p <端口>]` | 拉取最新镜像，自动保留 `data/` 数据与端口并清理旧镜像 |
| 卸载 | `oci-start-docker uninstall` | 删除容器与镜像，保留 `data/` 目录和 `docker.sh` 脚本 |
| 查看容器状态 | `docker ps -a` | 查看容器运行状态 |
| 查看日志 | `docker logs oci-start` | 输出容器日志 |
| 实时跟踪日志 | `docker logs -f oci-start` | 实时跟踪容器日志 |

</details>

部署完成后，按终端输出的实际访问地址 `http://<服务器 IP>:<端口>` 在浏览器中打开面板（例如指定 `-p 18423` 时为 `http://<服务器 IP>:18423`），使用配置的用户名和密码登录。

## 配置

### 基础配置

使用部署脚本（`oci-start.sh` / `docker.sh`）时没有固定默认端口：不传 `-p` 会在 `3001–9855` 范围内自动随机生成可用端口；如需固定端口可传 `-p <端口>`（例如 `-p 18423`，建议避开 `8080`、`8888`、`3000` 等常见熟知端口），后续 `restart` / `update` 会自动沿用上次端口。仅在脱离脚本直接手动运行 JAR 时，才可在配置文件中通过 `server.port` 指定端口。

```yaml
server:
  port: 18423
```

### 资源探针上报

已安装且凭据有效的资源探针会在后端升级重启后自动恢复上报。若旧探针没有凭据，或要使用新版脚本的错误日志，请在面板重新安装探针。在实例上运行 `journalctl -u vps-agent -n 30` 查看最近的上报错误。使用反向代理时，请确保 `POST /api/monitor/report` 原样转发 `Authorization` 请求头。启用 IP 白名单的面板还需允许探针的出口 IP。

### 实例 Ping 检测

自动检测每 5 分钟从面板所在主机或容器 Ping 实例的公网 IP。若实例运行正常却持续显示离线，请检查面板运行环境能否执行 `ping`，以及实例的 VCN 安全列表、网络安全组和系统防火墙是否允许来自面板出口 IP 的 ICMP Echo 请求。Ping 状态只反映这条网络路径的可达性。

### Nginx 反向代理

公网直连时，应用使用实际连接来源识别客户端 IP。只通过公网 `IP:<端口>` 访问时，保留 `client-ip.trusted-proxies` 的默认空值，应用就会忽略代理请求头。

#### 同机 Nginx 或宝塔

如果还需通过同一台主机上的 Nginx 或宝塔转发请求，请将本机回环地址加入可信代理，然后重启应用。

```yaml
server:
  port: 18423
  forward-headers-strategy: none
client-ip:
  trusted-proxies: "127.0.0.1/32,::1/128"
```

也可以用环境变量 `CLIENT_IP_TRUSTED_PROXIES` 指定可信代理 IP 或 CIDR，多个条目用逗号分隔。保持 `server.forward-headers-strategy: none`，并让 `server.tomcat.remoteip.remote-ip-header` 和 `server.tomcat.remoteip.protocol-header` 保持未设置状态。配置冲突时，应用会拒绝启动，以免容器提前改写连接来源。

在站点的 Nginx `server` 块中加入以下配置（请将示例端口 `18423` 替换为实际监听端口），确保登录路径（含 `/perform_login`）也经过此处。检查配置后重载 Nginx。

```nginx
location / {
    proxy_pass http://127.0.0.1:18423;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $remote_addr;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-Proto $scheme;
}
```

#### 客户端 IP 与登录封禁

- **单层代理。** 上例适用于 Nginx 直接接收公网流量的场景。Nginx 会覆盖客户端传入的 IP 请求头。应用仅对来自可信代理的请求读取 `X-Forwarded-For`，从右向左跳过可信代理，取第一个不受信任的地址。公网直连请求仍使用实际连接 IP。
- **封禁判定。** 其他 IP 请求头不参与登录封禁判定。若可信代理请求缺少 `X-Forwarded-For`、可信链路段包含非法地址，或无法确定客户端地址，受 IP 保护的接口将拒绝该请求。
- **CDN 和负载均衡。** 如果 Nginx 前面还有代理，请按实际链路配置可信地址和入口处的请求头清洗规则。
- **Docker 网络。** `docker.sh` 默认使用 `--network host`，同机 Nginx 反代时直接按上文配置回环地址即可。若自定义使用 Docker 桥接网络，应用看到的代理来源可能是网桥地址：请先确认公网直连和反向代理的连接来源可以区分，再信任实际代理的单个 IP 或必要的最小 CIDR。若 NAT 将两者映射为同一地址，请先调整网络或隔离入口。不要信任整个内网、`0.0.0.0/0` 或 `::/0`。
- **历史误封。** 升级前产生的误封（例如 `127.0.0.1`）需要手动处理。请核对日志，在封禁管理中逐条解除已确认的误封。

#### VNC 控制台

使用 VNC 控制台时，在 Nginx 中另行配置 WebSocket 转发。

```nginx
location ~ ^/websockify/(\d+)$ {
    proxy_pass http://your-backend-ip:$1;
    proxy_http_version 1.1;
    proxy_set_header Upgrade $http_upgrade;
    proxy_set_header Connection "upgrade";
    proxy_set_header Host $host;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_read_timeout 86400;
}
```

> 从旧版本升级时，请删除旧的 `security` 配置，并按上述说明检查可信代理和 `server.forward-headers-strategy`。

## 截图

以下截图来自 OCI-Start 的 Redwood 界面，账号、实例、IP 地址和费用均为虚构的演示数据。

**业务概览**

<img width="960" alt="业务概览中的账号数、实例数与资源分布" src="./.github/assets/screenshots/dashboard-zh.png" />

<details>
<summary>查看实例、网络与预算管理界面</summary>

**实例列表**

<img width="960" alt="实例列表中的运行状态、规格和示例 IP 地址" src="./.github/assets/screenshots/instances-zh.png" />

**虚拟云网络**

<img width="960" alt="虚拟云网络列表中的网段、子网与网关" src="./.github/assets/screenshots/network-zh.png" />

**预算管理**

<img width="960" alt="月度预算、实际支出与预警状态" src="./.github/assets/screenshots/budgets-zh.png" />

</details>

## 赞助商

感谢以下组织对 OCI-Start 的支持。

| 赞助方 | 支持内容 |
| --- | --- |
| [ForZTN](https://sponsorship.forztn.com/github/doubleDimple/oci-start) | 项目赞助 |
| [YxVM](https://yxvm.com/aff.php?aff=762) | 服务器资源 |
| [NodeSeek](https://github.com/NodeSeekDev/NodeSupport) | 社区与基础设施支持 |
| [DartNode](https://dartnode.com) | 为开源项目提供 VPS |
| [<img src="https://edgeone.ai/media/34fe3a45-492d-4ea4-ae5d-ea1087ca7b4b.png" width="140" alt="Tencent EdgeOne" />](https://edgeone.ai/zh?from=github) | CDN 加速与安全防护 |

### 感谢 OpenAI

<a href="https://openai.com/brand/">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="./.github/assets/openai-blossom-white.svg" />
    <img src="./.github/assets/openai-blossom-black.svg" width="48" height="48" alt="OpenAI" />
  </picture>
</a>

感谢 OpenAI 为 OCI-Start 维护者提供免费的 ChatGPT Pro 订阅，支持项目的开发与日常维护。

<sub>OpenAI 标识归 OpenAI 所有。</sub>

## 贡献

欢迎提交 Issue 和 Pull Request。开发流程、分支命名和提交约定请参阅[贡献指南](./CONTRIBUTING.md)。

<a href="https://github.com/doubleDimple/oci-start/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=doubleDimple/oci-start" alt="OCI-Start 贡献者" />
</a>

## 捐赠

感谢每一位捐赠者。捐赠二维码在应用的「关于」页面。如希望在下表中署名，捐赠后可联系维护者。

<details>
<summary>查看捐赠记录</summary>

| 捐赠者 | 金额 / 物品 | 日期 |
|:------|:-----------|:-----|
| 柯南 | GCP 账号 | 2025-07-15 |
| Riva Milne | GCP 账号 | 2025-07-15 |
| Ja3pez | ¥30 | 2025-07-15 |
| 匿名用户 | ¥50 | 2025-07-15 |
| 匿名用户 | ¥215 | 2025-07-14 |
| 匿名用户 | 云账号 | 2025-04-13 |
| 匿名用户 | 云账号 | 2025-04-13 |
| xdfaka | ¥68 | 2025-04-13 |
| 匿名用户 | 云账号 | 2025-04-07 |
| 匿名用户 | ¥50 | 2025-04-06 |
| 匿名用户 | ¥9.9 | 2025-04-01 |
| 匿名用户 | ¥10 | 2025-04-01 |
| 匿名用户 | 云账号 | 2025-03-25 |
| 柯南 | 云账号 | 2025-03-15 |
| 匿名用户 | 云账号（升级） | 2025-03-08 |
| 匿名用户 | ¥9.9 | 2025-03-06 |
| 柯南 | ¥100 | 2025-03-01 |
| 匿名用户 | ¥200 | 2025-02-15 |
| 匿名用户 | ¥50 | 2024-11-05 |

</details>

## Star 趋势

<div align="center">

[![Star History Chart](https://star-history.dera.page/svg?repos=doubleDimple/oci-start&type=Date)](https://star-history.dera.page/#doubleDimple/oci-start&type=Date)

</div>

## 免责声明

- 本项目及相关脚本**仅用于测试、学习与研究**。
- 不保证内容的合法性、准确性、完整性与有效性，使用前请自行判断。
- 使用者需先遵守所在地区法律法规，一切使用后果由使用者自行承担。
- 维护者对脚本可能引发的任何问题（包括但不限于数据损失）**概不负责**。
- 如任何单位或个人认为本项目侵犯其权利，请提供身份与权属证明，核实后将及时删除相关内容。
- 任何方式查看本项目或使用相关脚本的行为，均视为已仔细阅读并接受本声明。
- 维护者保留随时变更或补充本声明的权利。

---

<div align="center">

**Made with care by [@doubleDimple](https://github.com/doubleDimple)**

如果这个项目对你有帮助，欢迎点一个 Star ⭐

</div>
