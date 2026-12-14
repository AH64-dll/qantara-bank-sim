export type Locale = "en" | "ar";

export const MESSAGES: Record<Locale, Record<string, string>> = {
  en: {
    brand: "Qantara Ledger Lab",
    subtitle: "Integrated Bank Day · Synthetic ORG-1",
    simBanner: "SIMULATION ONLY — Synthetic funds & identities (ORG-1)",
    runLabel: "Simulation ID",
    dateLabel: "Business date",
    clockLabel: "Server clock",
    signInHeading: "Authenticate with local Keycloak",
    signInHint: "Browser credentials remain in protected HttpOnly server sessions.",
    signInWeb: "Sign in (Web Client)",
    signInOps: "Sign in (Operations)",
    signInAudit: "Sign in (Audit & Review)",
    signOut: "Sign out",
    switchLang: "العربية",
    refresh: "Refresh authoritative view",
    printBtn: "Print / Export PDF",
    tellerTitle: "Teller Workstation",
    tillSelect: "Active Till",
    tillBalance: "Booked till balance",
    fundBtn: "Allocate Opening Cash (5,000 EGP)",
    depositBtn: "Post Cash Deposit",
    withdrawBtn: "Post Cash Withdrawal",
    countBtn: "Record Cash Count",
    accountRef: "Account reference",
    amountEgp: "Amount (EGP)",
    countedEgp: "Counted cash (EGP)",
    attemptLabel: "Attempt",
    clientInstId: "Business instruction ID",
    idempotencyKey: "Request key",
    receiptTitle: "Posted Receipt",
    payrollTitle: "Corporate Payroll & Dual Approval",
    submitPayrollBtn: "Submit Payroll",
    recipientRef: "Recipient account",
    approveBtn: "Approve Revision",
    rejectBtn: "Reject Revision",
    retryApproveBtn: "Retry Approval (Same Key)",
    revisionLabel: "Revision",
    stateLabel: "State",
    instructionLabel: "Instruction",
    postingLabel: "Posting reference",
    employeeTitle: "Account Statement & Live Activity",
    bookedLabel: "Booked balance",
    availableLabel: "Available balance",
    statementTitle: "Authoritative Statement Entries",
    activityTitle: "Scoped Live Activity Stream (SSE)",
    sseConnected: "Stream connected",
    sseDisconnected: "Stream disconnected",
    sseResynced: "Gap detected — authoritative view refreshed",
    disconnectBtn: "Disconnect stream",
    reconnectBtn: "Reconnect stream",
    simulateGapBtn: "Simulate gap & resync",
    noEntries: "No posted entries yet",
    noEvents: "No scoped activity events yet",
    reviewCloseTitle: "Discrepancy Review & Daily Close",
    expectedLabel: "Booked amount",
    countedLabel: "Counted amount",
    varianceLabel: "Variance",
    reviewNoteLabel: "Independent review note",
    submitReviewBtn: "Record Independent Review",
    closePeriodBtn: "Initiate Daily Close",
    loadSnapshotBtn: "Load Signed Snapshot",
    unresolvedLabel: "Unresolved variances",
    snapshotTitle: "Signed Close Snapshot",
    cutoffLabel: "Cutoff",
    sourceDigestLabel: "Source digest",
    signatureLabel: "Ed25519 signature",
    errorPrefix: "Rejected",
    err_SELF_APPROVAL: "Self-approval is prohibited across all logins of the same person.",
    err_FORBIDDEN: "Action denied by live authorization policy.",
    err_MANDATE_REVOKED: "Signatory mandate has been revoked.",
    err_STALE_REVISION: "Instruction revision is stale; reload before deciding.",
    err_KEY_REUSED: "Request key was already used with a different payload.",
    err_INTENT_CONFLICT: "Business instruction ID already exists with different terms.",
    err_INSUFFICIENT_FUNDS: "Insufficient spendable balance.",
    err_INSUFFICIENT_CASH: "Insufficient physical cash in till.",
    err_UNRESOLVED_CASH_VARIANCE: "Daily close blocked until cash shortage receives independent review.",
    err_NETWORK_INTERRUPTED: "Response interrupted before confirmation — retry with the same request key.",
    err_UNKNOWN: "Operation could not be completed."
  },
  ar: {
    brand: "مختبر قنطرة للدفاتر",
    subtitle: "اليوم المصرفي المتكامل · محاكاة ORG-1",
    simBanner: "محاكاة فقط — أموال وهويات افتراضية (ORG-1)",
    runLabel: "معرّف المحاكاة",
    dateLabel: "تاريخ العمل",
    clockLabel: "ساعة الخادم",
    signInHeading: "تسجيل الدخول عبر مزوّد الهوية المحلي",
    signInHint: "تبقى بيانات الجلسة محمية في الخادم عبر ملفات HttpOnly.",
    signInWeb: "دخول (بوابة الويب)",
    signInOps: "دخول (منصة العمليات)",
    signInAudit: "دخول (المراجعة والإغلاق)",
    signOut: "تسجيل الخروج",
    switchLang: "English",
    refresh: "تحديث البيانات الموثوقة",
    printBtn: "طباعة / تصدير PDF",
    tellerTitle: "محطة الصراف",
    tillSelect: "الصندوق النشط",
    tillBalance: "رصيد الصندوق الدفتري",
    fundBtn: "تخصيص النقد الافتتاحي (٥٬٠٠٠ ج.م)",
    depositBtn: "ترحيل إيداع نقدي",
    withdrawBtn: "ترحيل سحب نقدي",
    countBtn: "تسجيل جرد النقدية",
    accountRef: "مرجع الحساب",
    amountEgp: "المبلغ (ج.م)",
    countedEgp: "النقد المعدود (ج.م)",
    attemptLabel: "المحاولة",
    clientInstId: "معرّف التعليمات",
    idempotencyKey: "مفتاح الطلب",
    receiptTitle: "إيصال الترحيل",
    payrollTitle: "الرواتب المؤسسية والاعتماد المزدوج",
    submitPayrollBtn: "إرسال دفعة الرواتب",
    recipientRef: "حساب المستفيد",
    approveBtn: "اعتماد المراجعة",
    rejectBtn: "رفض المراجعة",
    retryApproveBtn: "إعادة محاولة الاعتماد (نفس المفتاح)",
    revisionLabel: "رقم المراجعة",
    stateLabel: "الحالة",
    instructionLabel: "التعليمات",
    postingLabel: "مرجع القيد",
    employeeTitle: "كشف الحساب والنشاط المباشر",
    bookedLabel: "الرصيد الدفتري",
    availableLabel: "الرصيد المتاح",
    statementTitle: "قيود الكشف الموثوقة",
    activityTitle: "بث النشاط المباشر المقيّد (SSE)",
    sseConnected: "البث متصل",
    sseDisconnected: "تم قطع البث",
    sseResynced: "تم رصد فجوة — أُعيد تحديث الكشف الموثوق",
    disconnectBtn: "قطع البث",
    reconnectBtn: "إعادة الاتصال",
    simulateGapBtn: "محاكاة فجوة وإعادة المزامنة",
    noEntries: "لا توجد قيود مرحّلة بعد",
    noEvents: "لا توجد أحداث نشاط بعد",
    reviewCloseTitle: "مراجعة فروقات النقد والإغلاق اليومي",
    expectedLabel: "المبلغ الدفتري",
    countedLabel: "المبلغ المعدود",
    varianceLabel: "الفرق",
    reviewNoteLabel: "ملاحظة المراجع المستقل",
    submitReviewBtn: "تسجيل المراجعة المستقلة",
    closePeriodBtn: "بدء الإغلاق اليومي",
    loadSnapshotBtn: "عرض اللقطة الموقّعة",
    unresolvedLabel: "الفروقات غير المراجعة",
    snapshotTitle: "لقطة الإغلاق الموقّعة",
    cutoffLabel: "وقت القطع",
    sourceDigestLabel: "بصمة المصدر",
    signatureLabel: "توقيع Ed25519",
    errorPrefix: "مرفوض",
    err_SELF_APPROVAL: "يُحظر اعتماد المعاملة ذاتياً عبر أي جلسة دخول لنفس الشخص.",
    err_FORBIDDEN: "تم رفض الإجراء وفق سياسة الصلاحيات الحية.",
    err_MANDATE_REVOKED: "تم إلغاء تفويض المفوّض بالتوقيع.",
    err_STALE_REVISION: "رقم المراجعة قديم؛ يرجى التحديث قبل اتخاذ القرار.",
    err_KEY_REUSED: "تم استخدام مفتاح الطلب سابقاً ببيانات مختلفة.",
    err_INTENT_CONFLICT: "معرّف التعليمات موجود مسبقاً بشروط مختلفة.",
    err_INSUFFICIENT_FUNDS: "الرصيد المتاح غير كافٍ.",
    err_INSUFFICIENT_CASH: "النقد الفعلي في الصندوق غير كافٍ.",
    err_UNRESOLVED_CASH_VARIANCE: "الإغلاق اليومي محظور حتى تتم مراجعة عجز النقدية بشكل مستقل.",
    err_NETWORK_INTERRUPTED: "انقطع الرد قبل التأكيد — أعد المحاولة بنفس مفتاح الطلب.",
    err_UNKNOWN: "تعذّر إتمام العملية."
  }
};

export function tr(locale: Locale, key: string): string {
  return MESSAGES[locale][key] ?? MESSAGES.en[key] ?? key;
}

export function translateError(locale: Locale, code: string): string {
  return MESSAGES[locale]["err_" + code] ?? MESSAGES[locale].err_UNKNOWN;
}

const ARABIC_DIGITS = "٠١٢٣٤٥٦٧٨٩";

export function formatPiastres(piastresStr: string, locale: Locale): string {
  const val = BigInt(piastresStr || "0");
  const neg = val < 0n;
  const abs = neg ? -val : val;
  const pounds = (abs / 100n).toString();
  const rem = (abs % 100n).toString().padStart(2, "0");
  const useAr = locale === "ar";
  const thou = useAr ? "٬" : ",";
  const dec = useAr ? "٫" : ".";
  const toDigits = (s: string) =>
    useAr ? [...s].map((c) => (c >= "0" && c <= "9" ? ARABIC_DIGITS[Number(c)] : c)).join("") : s;
  let grouped = "";
  let c = 0;
  for (let i = pounds.length - 1; i >= 0; i -= 1) {
    if (c > 0 && c % 3 === 0) grouped = thou + grouped;
    grouped = pounds[i] + grouped;
    c += 1;
  }
  const num = `${neg ? "-" : ""}${toDigits(grouped)}${dec}${toDigits(rem)}`;
  return useAr ? `${num} ج.م` : `${num} EGP`;
}

export function egpToPiastres(raw: string): string | null {
  const normalized = raw
    .trim()
    .replace(/[٠-٩]/g, (d) => String(ARABIC_DIGITS.indexOf(d)))
    .replaceAll("٬", "")
    .replaceAll(",", "")
    .replaceAll("٫", ".");
  if (!/^[0-9]+(\.[0-9]{1,2})?$/.test(normalized)) return null;
  const [w, f = ""] = normalized.split(".");
  return (BigInt(w) * 100n + BigInt(f.padEnd(2, "0"))).toString();
}
