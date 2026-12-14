class MobileStrings {
  MobileStrings._();

  static const Map<String, String> en = {
    'brand.name': 'Qantara Ledger Lab',
    'environment.simulated': 'Simulation · No real funds',
    'environment.banner': 'SIM-CAIRO-01 · EG01 · ORG-1 · EGP-1',
    'account.available': 'Available balance',
    'payment.pending': 'Awaiting approval',
    'payment.review': 'Review transfer',
    'payment.unknown': 'Checking transfer status',
    'payment.selfApproval': 'Another authorized person must approve this payment.',
    'receipt.eg10Title': 'Customer Complaint & Dispute Rights (EG10 Simulated Disclosure)',
    'receipt.eg10Body':
        'Complaints receive a reference within 2 Egyptian working days, written response within 15 working days, and 15 working days for second review escalation.',
    'personal.tab': 'Personal (R01–R07)',
    'corporate.tab': 'Corporate Approvals (C01–C04 / S02)',
    'financing.conv': 'Conventional Term Loan (R06)',
    'financing.isl': 'Islamic Murabaha Sale (R06)',
    'approval.idempotencyKey': 'Preserved Idempotency-Key',
    'reconnect.checkStatus': 'Check authoritative status & regenerate receipt',
  };

  static const Map<String, String> ar = {
    'brand.name': 'مختبر قنطرة للمحاكاة المصرفية',
    'environment.simulated': 'محاكاة · لا تُستخدم أموال حقيقية',
    'environment.banner': 'SIM-CAIRO-01 · EG01 · ORG-1 · EGP-1',
    'account.available': 'الرصيد المتاح',
    'payment.pending': 'بانتظار الموافقة',
    'payment.review': 'مراجعة التحويل',
    'payment.unknown': 'جارٍ التحقق من حالة التحويل',
    'payment.selfApproval': 'يجب أن يعتمد هذه الدفعة شخص آخر مخوّل بذلك.',
    'receipt.eg10Title': 'حقوق شكاوى ومنازعات العملاء (إفصاح محاكاة EG10)',
    'receipt.eg10Body':
        'تحصل الشكوى على رقم مرجعي خلال يومي عمل مصريين، ورد مكتوب خلال ١٥ يوم عمل، ومهلة ١٥ يوم عمل للاعتراض والمراجعة المستقلة.',
    'personal.tab': 'خدمات الأفراد (R01–R07)',
    'corporate.tab': 'اعتمادات الشركات (C01–C04 / S02)',
    'financing.conv': 'تمويل تقليدي لأجل (R06)',
    'financing.isl': 'تمويل مرابحة إسلامية (R06)',
    'approval.idempotencyKey': 'مفتاح عدم التكرار المحفوظ',
    'reconnect.checkStatus': 'التحقق من الحالة الموثوقة وإعادة توليد الإيصال',
  };

  static String t(String locale, String key) {
    final map = locale == 'ar' ? ar : en;
    return map[key] ?? en[key] ?? key;
  }
}
