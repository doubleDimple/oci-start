import { tenantGet } from './tenant'

export interface OciBillingSubscription {
  id: string
  subscriptionPlanNumber: string
  planType: string
  accountType: string
  upgradeState: string
  upgradeStateDetails: string
  currencyCode: string
  isIntentToPay: boolean
  timeStart: string
  timePlanUpgrade: string
  organizationId: string
}

export interface OciPaymentOption {
  type: 'CREDIT_CARD' | 'PAYPAL' | 'OTHER' | string
  cardType?: string
  lastDigits?: string
  nameOnCard?: string
  timeExpiration?: string
  emailAddress?: string
  billingAgreementId?: string
}

export interface OciBillingAddress {
  companyName: string
  contactName: string
  emailAddress: string
  country: string
  state: string
  city: string
  line1: string
  postalCode: string
}

export interface OciInvoiceLastPayment {
  timePaidOn: string
  paidBy: string
  amountPaid: number | string | null
  method: 'CREDIT_CARD' | 'PAYPAL' | 'OTHER' | string
  cardType?: string
  lastDigits?: string
}

export interface OciInvoiceSummary {
  invoiceId: string
  invoiceNumber: string
  internalInvoiceId: string
  invoiceStatus: string
  invoiceType: string
  isPaid: boolean
  isPayable: boolean
  isPaymentFailed: boolean
  isDisplayDownloadPdf: boolean
  invoiceAmount: number
  invoiceAmountDue: number
  invoiceAmountCredited: number
  invoiceAmountAdjusted: number
  invoiceAmountApplied: number
  currencyCode: string
  currencySymbol: string
  timeInvoice: string
  timeInvoiceDue: string
  invoiceRefNumber: string
  invoicePoNumber: string
  partyName: string
  lastPayment: OciInvoiceLastPayment | null
}

export interface OciInvoicesSummaryStats {
  totalInvoices: number
  openCount: number
  pastDueCount: number
  paidCount: number
  totalAmount: number
  totalDue: number
  totalCredited: number
  currencyCode: string
  currencySymbol: string
}

export interface OciInvoicesResponse {
  tenantId: string
  tenancyName: string
  homeRegion: string
  subscription: OciBillingSubscription | null
  paymentOptions: OciPaymentOption[]
  billingAddress: OciBillingAddress | null
  subscriptionWarning?: string
  summary: OciInvoicesSummaryStats
  invoices: OciInvoiceSummary[]
  invoicesWarning?: string
}

export interface OciInvoiceLine {
  product: string
  orderNo: string
  partNumber: string
  timeStart: string
  timeEnd: string
  quantity: number | string | null
  netUnitPrice: number | string | null
  totalPrice: number | string | null
  currencyCode: string
  currencySymbol: string
}

export interface OciCreditCommitment {
  id: string
  timeStart: string
  timeEnd: string
  quantity: string
  fundedAllocationValue: number
  usedAmount: number
  availableAmount: number
}

export interface OciCreditPool {
  id: string
  serviceName: string
  productName: string
  partNumber: string
  status: string
  active: boolean
  promotional: boolean
  promoType: string
  programType: string
  pricingModel: string
  currencyCode: string
  originalPromoAmount: number
  fundedAllocationValue: number
  totalValue: number
  grantedAmount: number
  usedAmount: number
  availableAmount: number
  usagePercent: number
  timeStart: string
  timeEnd: string
  daysRemaining: number | null
  orderNumber: string
  csi: string
  dataCenterRegion: string
  commitments: OciCreditCommitment[]
}

export interface OciCreditsSummaryStats {
  currencyCode: string
  totalGranted: number
  totalUsed: number
  totalAvailable: number
  usagePercent: number
  activeCount: number
  promoCount: number
  totalPools: number
  nearestExpireAt: string
  nearestExpireDays: number | null
}

export interface OciCreditsResponse {
  tenantId: string
  tenancyName: string
  homeRegion: string
  subscription: OciBillingSubscription | null
  summary: OciCreditsSummaryStats
  credits: OciCreditPool[]
  creditsWarning?: string
}

interface ApiEnvelope<T> {
  success?: boolean
  code?: number
  message?: string
  data?: T
}

function unwrapEnvelope<T>(payload: ApiEnvelope<T> | T): T {
  if (payload && typeof payload === 'object' && 'data' in payload && payload.data !== undefined) {
    return payload.data
  }
  return payload as T
}

export async function getBillingInvoices(
  tenantId: string,
  opts: { status?: string; search?: string } = {},
  signal?: AbortSignal,
): Promise<OciInvoicesResponse> {
  const params: Record<string, unknown> = { tenantId }
  if (opts.status && opts.status !== 'ALL') params.status = opts.status
  if (opts.search && opts.search.trim()) params.search = opts.search.trim()
  const res = await tenantGet<ApiEnvelope<OciInvoicesResponse>>(
    '/cost/billing/invoices',
    params,
    { signal, timeout: 60000 },
  )
  return unwrapEnvelope(res)
}

export async function getBillingInvoiceLines(
  tenantId: string,
  internalInvoiceId: string,
  signal?: AbortSignal,
): Promise<OciInvoiceLine[]> {
  const res = await tenantGet<ApiEnvelope<OciInvoiceLine[]>>(
    '/cost/billing/invoice-lines',
    { tenantId, internalInvoiceId },
    { signal, timeout: 45000 },
  )
  const data = unwrapEnvelope(res)
  return Array.isArray(data) ? data : []
}

export function getBillingInvoicePdfUrl(tenantId: string, internalInvoiceId: string): string {
  const params = new URLSearchParams({
    tenantId,
    internalInvoiceId,
  })
  return `/cost/billing/invoice-pdf?${params.toString()}`
}

export async function getBillingCredits(
  tenantId: string,
  signal?: AbortSignal,
): Promise<OciCreditsResponse> {
  const res = await tenantGet<ApiEnvelope<OciCreditsResponse>>(
    '/cost/billing/credits',
    { tenantId },
    { signal, timeout: 60000 },
  )
  return unwrapEnvelope(res)
}
