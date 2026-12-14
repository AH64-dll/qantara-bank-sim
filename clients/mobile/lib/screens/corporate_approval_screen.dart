import 'package:flutter/material.dart';
import '../api_client.dart';
import '../i18n.dart';
import '../money.dart';
import '../tokens.dart';

class CorporateApprovalScreen extends StatefulWidget {
  const CorporateApprovalScreen({super.key, required this.locale});

  final String locale;

  @override
  State<CorporateApprovalScreen> createState() => _CorporateApprovalScreenState();
}

class _CorporateApprovalScreenState extends State<CorporateApprovalScreen> {
  final MobileApiClient _api = MobileApiClient();
  final MobileApprovalSession _session = MobileApprovalSession(
    clientInstructionId: 'cli-payroll-corp-001',
    idempotencyKey: 'idem-payroll-corp-001',
    amountPiastres: BigInt.from(300000),
    preparerActorId: 'corp-prep',
    activeActorId: 'corp-sign',
  );

  @override
  Widget build(BuildContext context) {
    final isAr = widget.locale == 'ar';
    final formatted = EgpMoney.format(_session.amountPiastres, arabic: isAr);

    return Padding(
      padding: const EdgeInsets.all(QantaraTokens.space4),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.stretch,
        children: [
          Text(MobileStrings.t(widget.locale, 'payment.review'),
              style: Theme.of(context).textTheme.titleLarge),
          const SizedBox(height: QantaraTokens.space2),
          Directionality(textDirection: TextDirection.ltr, child: Text(formatted)),
          Text('Idempotency-Key: ${_session.idempotencyKey}'),
          const SizedBox(height: QantaraTokens.space4),
          ConstrainedBox(
            constraints: const BoxConstraints(minHeight: QantaraTokens.touchTargetMinPx),
            child: ElevatedButton(
              onPressed: () async {
                await _api.authorizeOrRecover(_session, dropResponseOnce: false);
                if (mounted) setState(() {});
              },
              child: Text(MobileStrings.t(widget.locale, 'payment.pending')),
            ),
          ),
          if (_session.status == MobileInstructionStatus.unknownChecking) ...[
            const SizedBox(height: QantaraTokens.space3),
            Text(MobileStrings.t(widget.locale, 'payment.unknown')),
            ElevatedButton(
              onPressed: () async {
                await _api.checkAuthoritativeStatus(_session);
                if (mounted) setState(() {});
              },
              child: Text(MobileStrings.t(widget.locale, 'reconnect.checkStatus')),
            ),
          ],
        ],
      ),
    );
  }
}
