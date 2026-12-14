import 'package:flutter_test/flutter_test.dart';
import '../lib/api_client.dart';
import '../lib/i18n.dart';
import '../lib/money.dart';

void main() {
  test('EgpMoney normalizes Western and Arabic-Indic sample amounts to 123450 piastres', () {
    final en = EgpMoney.normalize('1,234.50');
    final ar = EgpMoney.normalize('١٬٢٣٤٫٥٠');
    expect(en.ok, isTrue);
    expect(ar.ok, isTrue);
    expect(en.piastres, equals(BigInt.from(123450)));
    expect(ar.piastres, equals(BigInt.from(123450)));
    expect(EgpMoney.normalize('12.345').ok, isFalse);
  });

  test('MobileStrings provides required EN and AR sample copy and EG10', () {
    expect(MobileStrings.t('en', 'environment.simulated'), 'Simulation · No real funds');
    expect(MobileStrings.t('ar', 'environment.simulated'), 'محاكاة · لا تُستخدم أموال حقيقية');
    expect(MobileStrings.t('en', 'receipt.eg10Body').contains('15'), isTrue);
    expect(MobileStrings.t('ar', 'receipt.eg10Body').contains('١٥'), isTrue);
  });

  test('MobileApiClient denies self-approval locally before network mutation', () async {
    final api = MobileApiClient();
    final selfSession = MobileApprovalSession(
      batchId: 'PAYBATCH-0001',
      clientInstructionId: 'cli-1',
      idempotencyKey: 'idem-1',
      amountPiastres: BigInt.from(300000),
      preparerActorId: 'corp-prep',
      activeActorId: 'corp-prep',
    );
    await api.authorizeOrRecover(selfSession);
    expect(selfSession.status, MobileInstructionStatus.rejected);
    expect(selfSession.lastErrorCode, 'SELF_APPROVAL');
  });
}
