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
    actorLabel: "Actor",
    colIndex: "#",
    colDate: "Date",
    colSide: "Side",
    colAmount: "Amount",
    colPosting: "Posting",
    colBook: "Book",
    colDebits: "Debits",
    colCredits: "Credits",
    guideTitle: "Integrated Bank Day Walkthrough (D2)",
    guideBadge: "Official Guided Operations · ORG-1",
    guideSummary: "Follow a full banking day across branches: fund tills, run dual-control payroll, verify live SSE updates, reconcile cash shortages, and seal the business day.",
    guideStepsTitle: "3-Step Bank Day Guide",
    guideStep1: "Sign in via Keycloak (Web Client, Operations, or Audit & Review) to open a secure server session.",
    guideStep2: "Post till deposits/withdrawals, prepare/approve dual-control payroll (preparer != approver), or inspect live SSE activity.",
    guideStep3: "At close of day, independently review any open cash variance before sealing the Ed25519 period snapshot.",
    glossaryTitle: "Beginner Glossary (Banking Day)",
    glossaryAvailableTitle: "Available vs. Booked Balance",
    glossaryAvailableDef: "Booked includes all settled entries; Available deducts active holds so funds cannot be spent twice.",
    glossaryDualControlTitle: "Maker-Checker Payroll Approval",
    glossaryDualControlDef: "One employee prepares payroll and another authorized signatory must approve that exact revision.",
    glossaryIdempotencyTitle: "Request Key (Idempotency)",
    glossaryIdempotencyDef: "Reusing the same request key after a dropped response recovers safely without duplicate debits.",
    glossaryCloseTitle: "Daily Close Gate & Ed25519 Seal",
    glossaryCloseDef: "Period close refuses to seal while any till shortage remains unreviewed, then signs trial balance totals with Ed25519.",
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
    actorLabel: "الحساب النشط",
    colIndex: "م",
    colDate: "التاريخ",
    colSide: "الجانب",
    colAmount: "المبلغ",
    colPosting: "القيد",
    colBook: "الدفتر",
    colDebits: "المدين",
    colCredits: "الدائن",
    guideTitle: "دليل اليوم المصرفي المتكامل (D2)",
    guideBadge: "عمليات إرشادية رسمية · ORG-1",
    guideSummary: "نفّذ دورة يوم مصرفي كاملة: تمويل الصندوق النقدي، إرسال واعتماد الرواتب المزدوج، مراقبة البث المباشر (SSE)، مراجعة فروقات النقد، وإغلاق اليوم.",
    guideStepsTitle: "دليل التشغيل السريع (٣ خطوات)",
    guideStep1: "سجّل الدخول عبر Keycloak (بوابة الويب أو العمليات أو المراجعة والإغلاق) لفتح جلسة آمنة.",
    guideStep2: "نفّذ إيداعات/سحوبات الصراف، أو أرسل دفعة رواتب ليعتمدها مفوّض آخر، وتابع البث المباشر SSE.",
    guideStep3: "قبل إغلاق اليوم، سجّل مراجعة مستقلة لأي عجز نقدي مفتوح ثم اعتمد اللقطة الموقّعة بـ Ed25519.",
    glossaryTitle: "مسرد المصطلحات المبسط (اليوم المصرفي)",
    glossaryAvailableTitle: "الرصيد المتاح مقابل الدفتري",
    glossaryAvailableDef: "الدفتري يعرض كل القيود المرحّلة؛ والمتاح يستبعد المحجوزات النشطة لمنع الصرف المزدوج.",
    glossaryDualControlTitle: "اعتماد الرواتب الثنائي",
    glossaryDualControlDef: "شخص يعدّ الرواتب وشخص آخر مخوّل يراجع نفس رقم المراجعة ويعتمدها.",
    glossaryIdempotencyTitle: "مفتاح عدم التكرار (Idempotency)",
    glossaryIdempotencyDef: "إعادة الإرسال بنفس المفتاح عند انقطاع الاتصال تضمن عدم خصم المبلغ مرتين.",
    glossaryCloseTitle: "بوابة الإغلاق وتوقيع Ed25519",
    glossaryCloseDef: "يُمنع إغلاق اليوم ما دام هناك عجز نقدي غير مراجع، ثم تُختم الأرصدة رقمياً بتوقيع Ed25519.",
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
