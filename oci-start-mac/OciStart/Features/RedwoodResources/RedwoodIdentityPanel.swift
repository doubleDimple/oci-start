import SwiftUI
import AppKit

/// Resource identity, its primary operations, and related resources share a stable header.
struct RedwoodIdentityPanel: View {
    let instance: Bool
    let row: RedwoodRecord
    let navigate: (NavID) -> Void
    let open: (String,RedwoodRecord) -> Void
    let back: () -> Void
    let refresh: () -> Void
    let metrics: () -> Void
    @EnvironmentObject private var appearance: AppearanceController
    @EnvironmentObject private var session: AppSession
    @StateObject private var instances = InstancesViewModel()
    @StateObject private var tenants = TenantsViewModel()
    @Binding var tab: String
    @State private var polling: RedwoodAction?

    private var dark: Bool { appearance.isDarkEffective }
    private var subject: RedwoodRecord? { instance ? row["permissionContext"] as? RedwoodRecord : row }
    private func allows(_ permission: String) -> Bool { redwoodGrants(subject,permission) }
    private var item: InstanceItem { InstanceJSON.parseItem(row) }
    private var account: TenantItem? {
        guard !instance, let bytes = try? JSONSerialization.data(withJSONObject:row) else { return nil }
        return try? JSONDecoder().decode(TenantItem.self,from:bytes)
    }
    private var name: String { instance ? row.firstText("displayName","instanceId","id") : row.firstText("defName","tenancyName","userName","id") }
    private var active: Bool {
        if instance { return row.valueText("state").uppercased() == "RUNNING" }
        return row["isActive"] as? Bool != false && row["active"] as? Bool != false
    }
    private var color: Color { active ? AppTheme.success : AppTheme.warning(dark) }
    private var meta: String {
        if instance {
            return [row.valueText("shape"),[row.valueText("ocpus") + " OCPU",row.valueText("memoryInGBs") + " GB"].joined(separator:" / "),row.firstText("regionCode","regionName"),row.valueText("availabilityDomain")].filter { !$0.isEmpty }.joined(separator:" · ")
        }
        return [row.firstText("tenancyName","userName"),row.valueText("region"),row.valueText("accountTypeName")].filter { !$0.isEmpty }.joined(separator:" · ")
    }
    private var tabs: [(String,String)] {
        if instance { return [("overview",resourceText("概览","Overview")),("network",resourceText("网络","Network")),("storage",resourceText("存储","Storage")),("monitoring",resourceText("监控与云代理","Monitoring and agent")),("commands",resourceText("运行命令","Run Command")),("tools",resourceText("工具","Tools"))] }
        return [("overview",resourceText("账号信息","Account information")),("manage",resourceText("账号管理","Management"))]
    }
    private var card: some View {
        RoundedRectangle(cornerRadius:6).fill(AppTheme.cardBg(dark)).overlay(RoundedRectangle(cornerRadius:6).strokeBorder(AppTheme.border(dark),lineWidth:1))
    }
    private let instanceAccess = ["start":"INSTANCE_POWER","stop":"INSTANCE_POWER","name":"INSTANCE_UPDATE","cfg":"INSTANCE_UPDATE","boot":"VOLUME_MANAGE","vpu":"VOLUME_MANAGE","chgip":"NETWORK_MANAGE","en6":"NETWORK_MANAGE","mg6":"NETWORK_MANAGE","vnic":"NETWORK_MANAGE","ssh":"INSTANCE_REINSTALL","console":"INSTANCE_REINSTALL","dd":"INSTANCE_REINSTALL","term":"INSTANCE_DELETE"]
    private func actions(_ ids: [String]) -> [InstanceActionItem] {
        InstanceActionPanel.actions(for:item,model:instances).filter { action in
            ids.contains(action.id) && (instanceAccess[action.id].map(allows) ?? true)
        }
    }
    private func actionName(_ action: InstanceActionItem) -> String {
        let en = ["start":"Start","stop":"Stop","remark":"Edit remark","name":"Rename","cfg":"Edit shape","boot":"Resize volume","vpu":"Change VPU","chgip":"Change IP","en6":"Enable IPv6","mg6":"Manage IPv6","vnic":"Manage VNICs","ssh":"SSH","console":"Console","dd":"Reinstall","term":"Terminate","del":"Remove local record"]
        return resourceText(action.title,en[action.id] ?? action.title)
    }

    var body: some View {
        VStack(alignment:.leading,spacing:12) {
            VStack(alignment:.leading,spacing:12) {
                HStack(spacing:7) {
                    Button(action:back) { Image(systemName:"chevron.left") }.buttonStyle(PlainButtonStyle())
                    Text(instance ? resourceText("计算 / 实例","Compute / Instances") : resourceText("身份与管理 / 租户","Identity and administration / Tenancies"))
                    Text("/"); Text(name).lineLimit(1)
                }.font(.caption).foregroundColor(AppTheme.textSecondary(dark))
                HStack(spacing:12) {
                    Image(systemName:instance ? "server.rack" : "building.2").font(.system(size:21)).foregroundColor(color).frame(width:42,height:42)
                        .background(RoundedRectangle(cornerRadius:5).fill(AppTheme.statusBg(color,dark)))
                    VStack(alignment:.leading,spacing:4) {
                        HStack {
                            Text(name).font(.system(size:22,weight:.semibold)).lineLimit(2)
                            Text(instance ? row.valueText("state") : (active ? resourceText("有效","Active") : resourceText("停用","Inactive")))
                                .font(.caption).foregroundColor(color).padding(.horizontal,7).padding(.vertical,3).background(Capsule().fill(AppTheme.statusBg(color,dark)))
                        }
                        Text(meta).font(.system(size:12,design:.monospaced)).foregroundColor(AppTheme.textSecondary(dark)).lineLimit(2)
                    }
                    Spacer(minLength:0)
                }
                if instance {
                    HStack(spacing:8) {
                        ForEach(actions(["start","stop","ssh","console"])) { act in Button(actionName(act),action:act.action) }
                        if item.isStopped && allows("INSTANCE_POWER") {
                            Button(resourceText("轮询启动","Schedule start")) { preparePolling(resize:false) }
                        }
                        let more = actions(["name","remark","cfg","chgip","boot","vpu","dd","term","del"])
                        if !more.isEmpty { Menu(resourceText("更多操作","More actions")) { ForEach(more) { act in Button(actionName(act),action:act.action) } }.fixedSize() }
                    }
                } else if let item = account {
                    HStack {
                        Button(resourceText("云控制台","Cloud Console")) { openConsole(item) }
                        Button(resourceText("配置代理","Configure proxy")) { tenants.openProxyQuick(item) }
                        Button(resourceText("修改名称","Rename")) { tenants.openEditName(item) }
                        Button(resourceText("管理账号","Manage account")) { navigate(.tenantManage) }
                    }
                }
                Divider()
                ScrollView(.horizontal,showsIndicators:false) {
                    HStack(spacing:16) {
                        ForEach(tabs.indices,id:\.self) { index in
                            let choice = tabs[index]
                            Button(action:{ tab = choice.0 }) {
                                VStack(spacing:7) { Text(choice.1).font(.system(size:13,weight:choice.0 == tab ? .semibold : .regular))
                                    Rectangle().fill(choice.0 == tab ? AppTheme.brand(dark) : Color.clear).frame(height:2) }
                            }.buttonStyle(PlainButtonStyle())
                        }
                    }
                }
            }.padding(16).background(card)
            if instance { instanceSection } else { tenantSection }
        }
        .background(Color.clear.sheet(item:$polling) { form in
            ResourceActionForm(action:form,context:name,onCancel:{ polling = nil },submitAction:{ body in
                guard let delay = body["loopTime"] as? Int, (15...3600).contains(delay) else { throw APIError.serverMessage(resourceText("轮询间隔为 15–3600 秒。","Use a polling interval between 15 and 3600 seconds.")) }
                let hours = body.valueText("dayGap").components(separatedBy:"-")
                guard hours.count == 2, hours.allSatisfy({ Int($0).map { (0...23).contains($0) } == true }) else { throw APIError.serverMessage(resourceText("请输入有效时段，例如 0-23。","Enter a valid hour range, for example 0-23.")) }
                return try await RedwoodResourceService(baseURL:session.serverURL).write(form.path,body)
            },onSaved:{ _ in polling = nil; refresh() })
        })
        .sheet(item:$instances.activeSheet,onDismiss:refresh) { sheet in InstanceSheetHost(sheet:sheet,model:instances) }
        .background(Color.clear.sheet(item:$tenants.activeSheet,onDismiss:refresh) { sheet in TenantSheetHost(sheet:sheet,model:tenants) })
        .background(Color.clear.sheet(isPresented:Binding(get:{ tenants.quotaParent != nil },set:{ if !$0 { tenants.closeQuota() } })) { TenantQuotaView(model:tenants).frame(minWidth:740,minHeight:510) })
        .background(Color.clear.sheet(isPresented:Binding(get:{ instances.sshItem != nil || instances.consoleItem != nil || instances.vnicItem != nil },set:{ if !$0 { instances.closeSSH(); instances.closeConsole(); instances.closeVnic() } })) {
            if let row = instances.sshItem { InstanceSSHView(item:row,onBack:{ instances.closeSSH() }).frame(minWidth:720,minHeight:480) }
            else if let row = instances.consoleItem { InstanceConsoleView(item:row,onBack:{ instances.closeConsole() }).frame(minWidth:720,minHeight:480) }
            else if let row = instances.vnicItem { InstanceVnicView(item:row,onBack:{ instances.closeVnic() }).frame(minWidth:720,minHeight:480) }
        })
    }
    private func tile<Content:View>(_ title: String, symbol: String,@ViewBuilder content:()->Content) -> some View {
        VStack(alignment:.leading,spacing:10) {
            Label(title,systemImage:symbol).font(.system(size:15,weight:.semibold))
            Divider()
            content()
            Spacer(minLength:0)
        }.padding(14).frame(maxWidth:.infinity,maxHeight:.infinity,alignment:.topLeading).background(card)
    }
    private func fields(_ names: [String]) -> some View {
        ForEach(names,id:\.self) { key in
            let value = row.valueText(key)
            VStack(alignment:.leading,spacing:2) { Text(RedwoodCatalog.label(key)).font(.caption).foregroundColor(AppTheme.textSecondary(dark))
                HStack {
                    Text(value.isEmpty ? "—" : value).font(.callout).lineLimit(2)
                    if !value.isEmpty && ["instanceId","tenantId","tenancy","publicIps","privateIps","ipv6Addresses","bootVolumeId","compartmentId","fingerprint","emailAddress"].contains(key) {
                        Button(action:{ NSPasteboard.general.clearContents(); NSPasteboard.general.setString(value,forType:.string) }) { Image(systemName:"doc.on.doc") }.buttonStyle(PlainButtonStyle()).help(resourceText("复制","Copy"))
                    }
                }
            }
        }
    }
    private func link(_ title: String,_ symbol: String,_ call: @escaping ()->Void) -> some View {
        Button(action:call) { HStack(spacing:8) { Image(systemName:symbol).frame(width:17);Text(title).lineLimit(2);Spacer();Image(systemName:"chevron.right").font(.caption) }.contentShape(Rectangle()) }
            .buttonStyle(PlainButtonStyle()).foregroundColor(AppTheme.brand(dark))
    }
    private func subpage(_ key: String) {
        guard let next = RedwoodCatalog.rows(key,in:row).first else { return }
        open(key,next)
    }
    @ViewBuilder private var instanceSection: some View {
        switch tab {
        case "overview":
            HStack(alignment:.top,spacing:12) {
                tile(resourceText("常规信息","General information"),symbol:"info.circle") {
                    fields(["tenancyName","regionName","availabilityDomain","shape","architecture","instanceId","remark"])
                    if allows("INSTANCE_UPDATE") { link(resourceText("轮询扩容","Schedule resize"),"cpu") { preparePolling(resize:true) } }
                    link(resourceText("账号详情","Account details"),"building.2") { navigate(.tenantDetail) }
                }
                tile(resourceText("实例访问","Instance access"),symbol:"network") {
                    fields(["publicIps","privateIps","ipv6Addresses"])
                    ForEach(actions(["ssh","vnic"])) { act in link(actionName(act),act.systemImage,act.action) }
                }
            }.fixedSize(horizontal:false,vertical:true)
            HStack(alignment:.top,spacing:12) {
                tile(resourceText("引导卷","Boot volume"),symbol:"externaldrive") { fields(["bootVolumeName","bootVolumeSizeInGBs","vpusPerGB"]); link(resourceText("查看存储","View storage"),"arrow.right") { tab = "storage" } }
                tile(resourceText("运维与控制台","Operations and console"),symbol:"terminal") {
                    ForEach(actions(["console","dd"])) { act in link(actionName(act),act.systemImage,act.action) }; link(resourceText("查询实例指标","Query instance metrics"),"waveform.path.ecg",metrics)
                }
            }.fixedSize(horizontal:false,vertical:true)
        case "network":
            tile(resourceText("网络配置","Network configuration"),symbol:"network") { fields(["publicIps","privateIps","ipv6Addresses","compartmentId"]); ForEach(actions(["vnic","chgip","mg6","en6"])) { act in link(actionName(act),act.systemImage,act.action) } }
        case "storage":
            tile(resourceText("引导卷与块存储","Boot volume and block storage"),symbol:"externaldrive") {
                fields(["bootVolumeName","bootVolumeId","bootVolumeSizeInGBs","vpusPerGB"])
                ForEach(actions(["boot","vpu"])) { act in link(actionName(act),act.systemImage,act.action) }
                if allows("BASIC_READ") { link(resourceText("块存储与快照","Block storage and backups"),"externaldrive") { navigate(.blockStorage) } }
            }
        case "monitoring":
            tile(resourceText("实例监控与云代理","Instance monitoring and Cloud Agent"),symbol:"waveform.path.ecg") {
                link(resourceText("实例监控、代理插件及运行状态","Monitoring settings, plugins and runtime status"),"gearshape") { subpage("agentConfig") }
                link(resourceText("查询实例指标","Query instance metrics"),"chart.bar",metrics)
                link(resourceText("云监控与告警","Cloud monitoring and alarms"),"bell") { navigate(.monitoring) }
            }
        case "commands":
            tile(resourceText("运行命令","Run Command"),symbol:"terminal") { link(resourceText("执行记录与新命令","Execution history and new command"),"list.bullet") { subpage("commandHistory") } }
        default:
            tile(resourceText("实例工具","Instance tools"),symbol:"wrench.and.screwdriver") { ForEach(actions(["ssh","console","dd","vnic","term","del"])) { act in link(actionName(act),act.systemImage,act.action) } }
        }
    }
    @ViewBuilder private var tenantSection: some View {
        if let a = account {
            if tab == "overview" {
                HStack(alignment:.top,spacing:12) {
                    tile(resourceText("租户资料","Tenancy information"),symbol:"person.crop.square") {
                        fields(["tenancyName","tenancy","tenantId","emailAddress","region","accountTypeName","accountCost","activeDays"])
                        link(resourceText("修改账号成本","Edit account cost"),"pencil") { tenants.openEditCost(a) }
                    }
                    tile(resourceText("快捷操作","Quick actions"),symbol:"bolt") {
                        link(resourceText("身份与凭证信息","Identity and credential details"),"person.crop.circle") { tenants.activeSheet = .accountDetail(a) }
                        if row.valueText("permissionMode").isEmpty { link(resourceText("资源配额","Resource quotas"),"chart.bar") { tenants.openQuota(a) } }
                        if allows("REGION_SUBSCRIBE") { link(resourceText("配额提额与扩区","Request a service limit increase"),"arrow.up.circle") { subpage("limits") } }
                        if allows("TRAFFIC_READ") { link(resourceText("查看流量","View traffic"),"waveform.path.ecg") { navigate(.tenantTraffic) } }
                        link(resourceText("导出 API 凭证","Export API credentials"),"square.and.arrow.up") { tenants.openExportOne(a) }
                        link(resourceText("其他账号管理操作","More account operations"),"gearshape") { tab = "manage" }
                    }
                }.fixedSize(horizontal:false,vertical:true)
                HStack(alignment:.top,spacing:12) {
                    miniList(group:"instances",title:resourceText("实例","Instances"),symbol:"server.rack",destination:.instances)
                    miniList(group:"regions",title:resourceText("订阅区域","Subscribed regions"),symbol:"globe",destination:.tenantRegions)
                }.fixedSize(horizontal:false,vertical:true)
            } else {
                tile(resourceText("账号管理","Account management"),symbol:"gearshape") {
                    link(resourceText("账号管理工作区","Account management workspace"),"building.2") { navigate(.tenantManage) }
                    link(resourceText("代理设置","Proxy settings"),"network") { tenants.openProxyQuick(a) }
                    if row.valueText("permissionMode").isEmpty { link(resourceText("邮箱绑定","Email settings"),"envelope") { tenants.openEmail(a) } }
                    if allows("DOMAIN_SECURITY_MANAGE") { link(resourceText("社交账号","Social accounts"),"person.2") { tenants.openSocial(a) } }
                    if allows("USER_READ") { link(resourceText("账号用户","Tenancy users"),"person") { navigate(.tenantUsers) } }
                    if allows("COST_READ") { link(resourceText("成本分析","Cost analysis"),"chart.bar") { navigate(.tenantCost) } }
                    if allows("AUDIT_READ") { link(resourceText("审计日志","Audit logs"),"list.bullet") { navigate(.tenantAudit) } }
                }
            }
        }
    }
    private func miniList(group: String,title: String,symbol: String,destination: NavID) -> some View {
        let rows = RedwoodCatalog.rows(group,in:row)
        return tile(title + " (\(rows.count))",symbol:symbol) {
            ForEach(Array(rows.prefix(5).enumerated()),id:\.offset) { entry in
                let name = RedwoodCatalog.title(entry.element,group:group)
                link(name,symbol) { open(group,entry.element) }
            }
            if rows.isEmpty { Text(resourceText("暂无记录","No records")).foregroundColor(.secondary).font(.caption) }
            link(resourceText("查看全部","View all"),"list.bullet") { navigate(destination) }
        }
    }
    private func preparePolling(resize: Bool) {
        var fields: [ResourceInput] = []
        if resize {
            fields += [ResourceInput("ocpu",.integer,row.valueText("ocpus")),ResourceInput("memory",.integer,row.valueText("memoryInGBs"))]
        }
        fields += [ResourceInput("loopTime",.integer,"30"),ResourceInput("dayGap",.text,"0-23"),ResourceInput("remark",required:false)]
        polling = RedwoodAction(resize ? "轮询扩容" : "轮询启动",resize ? "Schedule resize" : "Schedule start",
                                resize ? "/boot/instanceTask/resize" : "/boot/instanceTask/start",["instanceDetailId":row.localResourceID],fields)
    }

    private func openConsole(_ item: TenantItem) {
        var parts = URLComponents()
        parts.scheme = "https"; parts.host = "cloud.oracle.com"; parts.path = "/"
        var query = [URLQueryItem]()
        if !item.tenancyName.isEmpty { query.append(URLQueryItem(name:"tenant",value:item.tenancyName)) }
        if !item.regionEn.isEmpty { query.append(URLQueryItem(name:"region",value:item.regionEn)) }
        if !item.emailAddress.isEmpty { query.append(URLQueryItem(name:"username",value:item.emailAddress)) }
        parts.queryItems = query.isEmpty ? nil : query
        if let url = parts.url { NSWorkspace.shared.open(url) }
    }
}
