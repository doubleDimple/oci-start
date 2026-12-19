<div align="center">

# OCI-Start

**Create, manage, and monitor instances from a web dashboard using the Oracle Cloud API.**

[![Stars](https://img.shields.io/github/stars/doubleDimple/oci-start?style=flat-square&logo=github&color=yellow)](https://github.com/doubleDimple/oci-start/stargazers)
[![License](https://img.shields.io/github/license/doubleDimple/oci-start?style=flat-square&color=blue)](LICENSE)
[![Issues](https://img.shields.io/github/issues/doubleDimple/oci-start?style=flat-square&color=orange)](https://github.com/doubleDimple/oci-start/issues)
[![Java](https://img.shields.io/badge/Java-8+-ED8B00?style=flat-square&logo=java&logoColor=white)](https://www.java.com)
[![Docker](https://img.shields.io/badge/Docker-Ready-2496ED?style=flat-square&logo=docker&logoColor=white)](https://www.docker.com)

[简体中文](./README.md) · **English**

[Features](#features) · [Quick Start](#quick-start) · [Configuration](#configuration) · [Screenshots](#screenshots) · [Sponsors](#sponsors)

</div>

> [!IMPORTANT]
> OCI-Start is open source. Never distribute a modified version that tricks users into deploying it to steal their cloud credentials.

## Features

| Area | Capabilities |
| --- | --- |
| Instances | Launch multiple instances concurrently across API accounts. Start, stop, sync, or terminate instances, monitor real-time traffic, and enter rescue mode. |
| Network and storage | Create secondary VNICs, rename boot volumes, adjust volume performance (VPU), switch between IPv4 and IPv6, and automate IP quality checks and switching. |
| Accounts and security | Manage API credentials for multiple tenancies, subscribe to and switch regions, edit security rules visually, and find or create admin users. |
| System | Manage resources through the web dashboard. API private keys stay in the local H2 database. The Telegram bot sends instance provisioning notifications and retains no account data. |

## Quick Start

### Requirements

| Component | Requirement |
| --- | --- |
| OS | Linux (Debian or Ubuntu recommended; CentOS / RHEL also supported) |
| Privileges | `root` shell required for both deployment scripts |
| Java | JDK 8 or later (`oci-start.sh` checks and installs it automatically) |
| Docker | Required for container deployment (`docker.sh` installs it automatically on Debian / Ubuntu) |

If you prefer to install the JDK manually on Debian or Ubuntu beforehand:

```bash
sudo apt update
sudo apt install default-jdk
```

### Deployment

Choose one of the two methods below and run the commands in a `root` shell.

> [!TIP]
> - **Port behavior**: When `-p` is omitted, both scripts automatically pick an unused random port between `3001` and `9855` and print the live `http://<public-ip>:<port>` URL once started. Pass `-p <port>` (or `--port <port>`) to pin a fixed port; **avoid common well-known ports like `8080`, `8888`, or `3000`** to reduce exposure to automated scans. `restart` and `update` preserve the previous port automatically unless you pass a new `-p`.
> - **Global shortcut commands**: After the first run, the scripts create `/usr/local/bin/oci-start` (script install) or `/usr/local/bin/oci-start-docker` (Docker install), so you can manage the service from any directory.

#### Script installation (recommended)

On first start, the script automatically checks and installs Java, websockify, and download tools (`jq`, `aria2`), supports multi-threaded downloads with automatic China mirror fallback, and installs the application JAR to `/root/oci-start/oci-start-release.jar`.

```bash
mkdir -p /root/oci-start && cd /root/oci-start
wget -O oci-start.sh https://raw.githubusercontent.com/doubleDimple/shell-tools/master/oci-start.sh
chmod +x oci-start.sh
./oci-start.sh start             # random unused port in 3001-9855
# ./oci-start.sh start -p 18423  # or specify a non-standard port with -p
```

<details>
<summary>Script management commands (after the first run, <code>oci-start</code> can be used anywhere)</summary>

| Action | Command | Notes |
| --- | --- | --- |
| Start (random port) | `oci-start start` | Picks an available port in `3001–9855` when `-p` is omitted |
| Start on a fixed port | `oci-start start -p 18423` | Accepts `1–65535` (avoid well-known ports); `--port` is also supported |
| Stop | `oci-start stop` | Stops the running process |
| Restart | `oci-start restart [-p <port>]` | Keeps the previous port by default; pass `-p` to change it |
| Check status | `oci-start status` | Shows running status and listening port |
| Update | `oci-start update [-p <port>]` | Downloads the latest release, backs up the old JAR, and rolls back automatically on startup failure |
| Uninstall | `oci-start uninstall` | Removes the app and symlink (keeps Java and websockify) |

</details>

#### Docker

The script checks and installs Docker (on Debian / Ubuntu) and websockify automatically, runs `lovele/oci-start:latest` with `--network host`, and persists `data/` and `logs/` in the script directory (override with `OCI_APP_DIR`).

```bash
mkdir -p oci-start-docker && cd oci-start-docker
wget -O docker.sh https://raw.githubusercontent.com/doubleDimple/shell-tools/master/docker.sh
chmod +x docker.sh
./docker.sh install             # random unused port in 3001-9855
# ./docker.sh install -p 18423  # or specify a non-standard port with -p
```

<details>
<summary>Container management commands (after the first run, <code>oci-start-docker</code> can be used anywhere)</summary>

| Action | Command | Notes |
| --- | --- | --- |
| Install and start | `oci-start-docker install [-p <port>]` | Picks a random port in `3001–9855` if `-p` is omitted (`start` also works) |
| Restart | `oci-start-docker restart [-p <port>]` | Keeps the previous port by default; pass `-p` to recreate on a new port |
| Update | `oci-start-docker update [-p <port>]` | Pulls the latest image, preserves `data/` and the port, and removes the old image |
| Uninstall | `oci-start-docker uninstall` | Removes the container and image while keeping `data/` and `docker.sh` |
| Check container status | `docker ps -a` | Inspect container state |
| View logs | `docker logs oci-start` | Print container logs |
| Follow logs | `docker logs -f oci-start` | Stream live container logs |

</details>

Once started, open the `http://<server-ip>:<port>` URL printed in the terminal (for example `http://<server-ip>:18423` if you passed `-p 18423`) and sign in with your configured credentials.

## Configuration

### Application port

There is no fixed default port when deploying with the scripts (`oci-start.sh` or `docker.sh`): omitting `-p` picks a random unused port in `3001–9855`, while passing `-p <port>` (for example `-p 18423`; avoid well-known ports like `8080`, `8888`, or `3000`) sets a fixed port that subsequent `restart` / `update` runs inherit automatically. When running the JAR manually without the scripts, you can set the port via `server.port`.

```yaml
server:
  port: 18423
```

### Resource agent reports

Agents with valid credentials resume reporting after the upgraded panel restarts. Reinstall the agent from the panel if it lacks credentials or you want the updated script's error logs. Run `journalctl -u vps-agent -n 30` on the instance to see recent errors. A reverse proxy must forward the `Authorization` header for `POST /api/monitor/report`. If the panel uses an IP allowlist, include the agent's egress IP.

### Instance Ping checks

Every five minutes, the panel host or container pings the public IP of each instance with automatic checks enabled. If a running instance appears offline, check that the panel can run `ping` and that the VCN security lists, network security groups, and instance firewall allow ICMP Echo requests from the panel's egress IP. Ping status only reflects reachability along this path.

### Nginx Reverse Proxy

#### Trusted proxies

By default, the application uses the IP address of the connection peer and ignores proxy headers. For direct access through a public `IP:<port>`, leave `client-ip.trusted-proxies` empty.

To support both direct public access and an Nginx or BaoTa proxy on the same host, add these settings and restart the application.

```yaml
server:
  port: 18423
  forward-headers-strategy: none
client-ip:
  trusted-proxies: "127.0.0.1/32,::1/128"
```

- You can also set `CLIENT_IP_TRUSTED_PROXIES` to a comma-separated list of trusted proxy IPs or CIDRs. It defaults to an empty list.
- Keep `server.forward-headers-strategy` set to `none`. Leave `server.tomcat.remoteip.remote-ip-header` and `server.tomcat.remoteip.protocol-header` unset. The application refuses to start with conflicting settings because they allow the servlet container to rewrite the connection peer before validation.

#### Forwarding client requests

Add the following location to the site's Nginx or BaoTa `server` block (replace the example port `18423` with your actual listening port). Ensure that login paths, including `/perform_login`, use the same headers, then check the configuration and reload Nginx.

```nginx
location / {
    proxy_pass http://127.0.0.1:18423;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $remote_addr;
    proxy_set_header X-Real-IP $remote_addr;
    proxy_set_header X-Forwarded-Proto $scheme;
}
```

- **Single proxy.** This configuration assumes Nginx receives public traffic directly and overwrites client-supplied IP headers. Direct public requests still use the connection IP.
- **Client IP selection.** For a request from a configured proxy, the application reads `X-Forwarded-For` from right to left, skips trusted proxies, and uses the first untrusted address. Other IP headers do not determine login bans. IP-protected endpoints reject requests from trusted proxies if the header is missing, an address in the trusted chain is malformed, or the client IP cannot be determined.
- **CDNs and load balancers.** If another service sits in front of Nginx, configure trusted proxies and sanitize incoming headers for that chain.
- **Docker.** `docker.sh` runs with `--network host` by default, so a same-host Nginx proxy can follow the loopback setup above directly. If you use a custom Docker bridge network, the application may see a bridge address as the proxy's IP: verify that proxied and direct requests have distinguishable peers, and if NAT gives both the same peer, adjust the network or isolate the entry points before trusting that IP. Trust only the actual proxy's IP or the smallest necessary CIDR. Avoid trusting entire private networks, `0.0.0.0/0`, or `::/0`.
- **Existing bans.** Historical bans, including mistaken bans on `127.0.0.1`, remain in place. Check the logs and use ban management to lift only confirmed mistaken bans.

#### VNC console

The VNC console also needs WebSocket forwarding.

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

> When upgrading from an older version, remove the old `security` block and review the trusted proxies and `server.forward-headers-strategy` settings above.

## Screenshots

These screenshots show the OCI-Start Redwood interface. All accounts, instances, IP addresses, and costs shown are fictional examples.

**Business overview**

<img width="960" alt="Business overview showing account totals, instance counts, and resource distribution" src="./.github/assets/screenshots/dashboard-en.png" />

<details>
<summary>View instances, networking, and budgets</summary>

**Instances**

<img width="960" alt="Instance list with lifecycle states, shapes, and example IP addresses" src="./.github/assets/screenshots/instances-en.png" />

**Virtual cloud networks**

<img width="960" alt="Virtual cloud networks with CIDR blocks, subnets, and gateways" src="./.github/assets/screenshots/network-en.png" />

**Budgets and alerts**

<img width="960" alt="Monthly budgets with actual spend and alert status" src="./.github/assets/screenshots/budgets-en.png" />

</details>

## Sponsors

Thank you to the organizations that support OCI-Start.

| Organization | Support |
| --- | --- |
| [ForZTN](https://sponsorship.forztn.com/github/doubleDimple/oci-start) | Project sponsorship |
| [YxVM](https://yxvm.com/aff.php?aff=762) | Server resources |
| [NodeSeek](https://github.com/NodeSeekDev/NodeSupport) | Community and infrastructure support |
| [DartNode](https://dartnode.com) | Free VPS hosting for open source |
| [<img src="https://edgeone.ai/media/34fe3a45-492d-4ea4-ae5d-ea1087ca7b4b.png" width="140" alt="Tencent EdgeOne">](https://edgeone.ai/?from=github) | CDN acceleration and security |

### Thanks to OpenAI

<a href="https://openai.com/brand/">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="./.github/assets/openai-blossom-white.svg" />
    <img src="./.github/assets/openai-blossom-black.svg" width="48" height="48" alt="OpenAI" />
  </picture>
</a>

Thank you to OpenAI for providing the OCI-Start maintainer with a complimentary ChatGPT Pro subscription to support development and day-to-day maintenance.

<sub>The OpenAI logo is a trademark of OpenAI.</sub>

## Contributing

Issues and pull requests are welcome. For the development workflow, branch names, and commit conventions, see the [contribution guide](./Contributing.en.md).

<a href="https://github.com/doubleDimple/oci-start/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=doubleDimple/oci-start" alt="OCI-Start contributors">
</a>

## Donations

Thanks to everyone who has supported this project. The donation QR code is available in the **About** page inside the app. If you'd like your name added to the list below, reach out to the maintainer after donating.

<details>
<summary>Donation history</summary>

| Donor | Amount / Item | Date |
|:------|:--------------|:-----|
| 柯南 | GCP account | 2025-07-15 |
| Riva Milne | GCP account | 2025-07-15 |
| Ja3pez | ¥30 | 2025-07-15 |
| Anonymous | ¥50 | 2025-07-15 |
| Anonymous | ¥215 | 2025-07-14 |
| Anonymous | Cloud account | 2025-04-13 |
| Anonymous | Cloud account | 2025-04-13 |
| xdfaka | ¥68 | 2025-04-13 |
| Anonymous | Cloud account | 2025-04-07 |
| Anonymous | ¥50 | 2025-04-06 |
| Anonymous | ¥9.9 | 2025-04-01 |
| Anonymous | ¥10 | 2025-04-01 |
| Anonymous | Cloud account | 2025-03-25 |
| 柯南 | Cloud account | 2025-03-15 |
| Anonymous | Cloud account (upgrade) | 2025-03-08 |
| Anonymous | ¥9.9 | 2025-03-06 |
| 柯南 | ¥100 | 2025-03-01 |
| Anonymous | ¥200 | 2025-02-15 |
| Anonymous | ¥50 | 2024-11-05 |

</details>

## Star History

<div align="center">

[![Star History Chart](https://star-history.dera.page/svg?repos=doubleDimple/oci-start&type=Date)](https://star-history.dera.page/#doubleDimple/oci-start&type=Date)

</div>

## Disclaimer

- This project and all related scripts are intended **strictly for testing, learning, and research**.
- No guarantee is made regarding the legality, accuracy, completeness, or effectiveness of any content. Use at your own discretion.
- Users must comply with the laws and regulations of their jurisdiction. All consequences arising from use are the sole responsibility of the user.
- The maintainer is **not liable** for any issues caused by the scripts, including but not limited to data loss or damage.
- If any party believes this project infringes on their rights, please provide proof of identity and ownership. Relevant content will be removed upon verification.
- Viewing this project, in any way, or using any of its scripts — directly or indirectly — constitutes acceptance of this disclaimer.
- The maintainer reserves the right to modify or supplement this disclaimer at any time.

---

<div align="center">

**Made with care by [@doubleDimple](https://github.com/doubleDimple)**

If this project helps you, consider giving it a Star ⭐

</div>
