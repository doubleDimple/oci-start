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
| 操作系统 | Linux，推荐 Debian 或 Ubuntu |
| Java | 脚本部署需要 JDK 8 或更高版本 |
| Docker | 使用容器部署时需要 |

在 Debian 或 Ubuntu 上可用以下命令安装 JDK。

```bash
sudo apt update
sudo apt install default-jdk
```

### 部署

在服务器的 root Shell 中选择一种方式部署。以下示例统一使用端口 `9856`。

#### 脚本部署（推荐）

脚本启动时会检查 Java 和 websockify，并在首次部署时下载应用。

```bash
mkdir -p oci-start && cd oci-start
wget -O oci-start.sh https://raw.githubusercontent.com/doubleDimple/shell-tools/master/oci-start.sh
chmod +x oci-start.sh
./oci-start.sh start -p 9856
```

<details>
<summary>服务管理命令</summary>

| 操作 | 命令 |
| --- | --- |
| 在示例端口启动 | `./oci-start.sh start -p 9856` |
| 停止 | `./oci-start.sh stop` |
| 重启 | `./oci-start.sh restart` |
| 查看状态 | `./oci-start.sh status` |
| 升级 | `./oci-start.sh update` |
| 卸载 | `./oci-start.sh uninstall` |

</details>

#### Docker 部署

```bash
mkdir -p oci-start-docker && cd oci-start-docker
wget -O docker.sh https://raw.githubusercontent.com/doubleDimple/shell-tools/master/docker.sh
chmod +x docker.sh
./docker.sh install -p 9856
```

<details>
<summary>容器管理命令</summary>

| 操作 | 命令 |
| --- | --- |
| 查看容器状态 | `docker ps -a` |
| 查看日志 | `docker logs oci-start` |
| 实时跟踪日志 | `docker logs -f oci-start` |
| 卸载 | `./docker.sh uninstall` |

</details>

部署完成后，在浏览器中打开 `http://<服务器 IP>:9856`，使用配置的用户名和密码登录。

## 配置

### 基础配置

应用默认端口为 `9856`。使用部署脚本时可通过 `-p` 指定端口，直接运行应用时可设置 `server.port`。

```yaml
server:
  port: 9856
```

### Nginx 反向代理

公网直连时，应用使用实际连接来源识别客户端 IP。只通过公网 `IP:9856` 访问时，保留 `client-ip.trusted-proxies` 的默认空值，应用就会忽略代理请求头。

#### 同机 Nginx 或宝塔

如果还需通过同一台主机上的 Nginx 或宝塔转发请求，请将本机回环地址加入可信代理，然后重启应用。

```yaml
server:
  port: 9856
  forward-headers-strategy: none
client-ip:
  trusted-proxies: "127.0.0.1/32,::1/128"
```

也可以用环境变量 `CLIENT_IP_TRUSTED_PROXIES` 指定可信代理 IP 或 CIDR，多个条目用逗号分隔。保持 `server.forward-headers-strategy: none`，并让 `server.tomcat.remoteip.remote-ip-header` 和 `server.tomcat.remoteip.protocol-header` 保持未设置状态。配置冲突时，应用会拒绝启动，以免容器提前改写连接来源。

在站点的 Nginx `server` 块中加入以下配置，确保登录路径（含 `/perform_login`）也经过此处。检查配置后重载 Nginx。

```nginx
location / {
    proxy_pass http://127.0.0.1:9856;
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
- **Docker 网桥。** 应用看到的代理来源可能是网桥地址。先确认公网直连和反向代理的连接来源可以区分，再信任实际代理的单个 IP 或必要的最小 CIDR。若 NAT 将两者映射为同一地址，请先调整网络或隔离入口。不要信任整个内网、`0.0.0.0/0` 或 `::/0`。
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

### ChatGPT Pro 订阅申请

<a href="https://openai.com/brand/">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="./.github/assets/openai-blossom-white.svg" />
    <img src="./.github/assets/openai-blossom-black.svg" width="48" height="48" alt="OpenAI" />
  </picture>
</a>

OCI-Start 维护者已向 OpenAI 申请免费的 ChatGPT Pro 订阅，用于项目开发和维护。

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
