import Foundation

private let governanceLabels = [
    "createInitialAlert":"创建初始预警","budgetProcessingPeriodStartOffset":"账单周期起始日","targetCompartmentId":"目标区间 OCID",
    "alertType":"预警类型","thresholdType":"阈值类型","alertThreshold":"预警阈值","alertRecipients":"预警收件人","alertMessage":"预警消息",
    "customQuery":"自定义查询","mode":"检索模式","keyword":"关键词","resourceIds":"调度目标","subnetIds":"子网","topicId":"通知主题",
    "sourceType":"源端点类型","destType":"目标端点类型","sourceAddress":"源 IP","sourceVnicId":"源 VNIC","destAddress":"目标 IP","destVnicId":"目标 VNIC",
    "sourcePort":"源端口","destPort":"目标端口","icmpType":"ICMP 类型","icmpCode":"ICMP 代码","biDirectional":"双向分析",
    "templateKey":"事件模板","condition":"自定义条件","nameservers":"权威名称服务器","envelopeId":"信封 ID","opcRequestId":"请求 ID",
    "recipientCount":"收件人数","suppressedRecipients":"已抑制的收件人","submittedAt":"提交时间","alertRuleWarning":"预警规则提示",
    "totalBudgetAmount": "月度预算总额", "totalActualSpend": "实际支出", "totalForecastedSpend": "预测支出",
    "alertRuleCount": "预警规则数", "totalResources": "资源总数", "resourceTypeCount": "资源类型数",
    "idleTotalCount": "闲置资源", "unattachedStorageGb": "未挂载存储（GB）", "estimatedMonthlySaving": "预计每月节省",
    "pendingRecommendations": "待处理建议", "totalPendingResources": "待处理资源", "criticalCount": "严重",
    "securityScore": "安全评分", "openCount": "未解决", "highCount": "高风险",
    "totalTopics": "主题总数", "activeSubscriptions": "有效订阅", "pendingSubscriptions": "待确认订阅",
    "totalRules": "规则总数", "enabledRules": "已启用", "disabledRules": "已停用",
    "totalIncidents": "工单总数", "closedCount": "已关闭", "startActionCount": "启动任务", "stopActionCount": "停止任务",
    "totalSenders": "发件人总数", "activeSenders": "有效发件人", "healthyCount": "健康", "freeTierCount": "免费层",
    "availableCount": "可用", "stoppedCount": "已停止", "budgets": "预算", "amount": "额度", "actualSpend": "实际支出",
    "forecastedSpend": "预测支出", "idleFindings": "闲置资源", "resourceType": "资源类型", "detail": "详情",
    "typeCounts": "资源分布", "count": "数量", "recommendations": "优化建议", "importance": "重要性",
    "estimatedCostSaving": "预计节省", "categories": "类别", "problems": "安全问题", "riskLevel": "风险等级",
    "resourceName": "资源名称", "lifecycleDetail": "生命周期详情", "topics": "通知主题", "incidents": "支持工单",
    "ticketNumber": "工单号", "title": "标题", "tests": "路径测试", "sourceEndpoint": "源端点",
    "destinationEndpoint": "目标端点", "schedules": "调度计划", "action": "操作", "recurrenceDetails": "重复规则",
    "senders": "发件人", "emailAddress": "邮件地址", "loadBalancers": "负载均衡器", "shapeName": "规格",
    "zones": "DNS 区域", "zoneType": "区域类型", "scope": "范围", "databases": "自治数据库",
    "dbName": "数据库名", "dbWorkload": "工作负载", "records": "DNS 记录", "domain": "域名", "rtype": "记录类型",
    "rdata": "记录值", "activities": "工单动态", "activityAuthor": "操作人", "activityType": "类型", "comments": "备注",
    "subscriptions": "主题订阅", "alertRules": "预警规则", "threshold": "阈值", "recipients": "收件人",
    "items": "搜索结果", "compartmentId": "区间 OCID", "actions": "资源操作", "endpoint": "端点", "weight": "权重"
]

func governanceLabel(_ key: String) -> String {
    let fallback = RedwoodCatalog.label(key)
    return governanceLabels[key].map { resourceText($0, fallback) } ?? fallback
}
