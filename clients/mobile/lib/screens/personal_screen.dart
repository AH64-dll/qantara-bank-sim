import 'package:flutter/material.dart';
import '../i18n.dart';
import '../money.dart';
import '../tokens.dart';

class PersonalBankingScreen extends StatelessWidget {
  const PersonalBankingScreen({super.key, required this.locale});

  final String locale;

  @override
  Widget build(BuildContext context) {
    final isAr = locale == 'ar';
    final available = EgpMoney.format(BigInt.from(300000), arabic: isAr);
    final convTotal = EgpMoney.format(BigInt.from(1020000), arabic: isAr);
    final islOutstanding = EgpMoney.format(BigInt.from(990000), arabic: isAr);

    return ListView(
      padding: const EdgeInsets.all(QantaraTokens.space4),
      children: [
        Card(
          child: Padding(
            padding: const EdgeInsets.all(QantaraTokens.space4),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text(MobileStrings.t(locale, 'account.available')),
                const SizedBox(height: QantaraTokens.space2),
                Directionality(
                  textDirection: TextDirection.ltr,
                  child: Text(available, style: Theme.of(context).textTheme.headlineSmall),
                ),
              ],
            ),
          ),
        ),
        const SizedBox(height: QantaraTokens.space3),
        Card(
          child: Padding(
            padding: const EdgeInsets.all(QantaraTokens.space4),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text('R06 · CONV: $convTotal'),
                const SizedBox(height: QantaraTokens.space2),
                Text('R06 · ISL Murabaha: $islOutstanding'),
                const SizedBox(height: QantaraTokens.space3),
                Text(MobileStrings.t(locale, 'receipt.eg10Title'),
                    style: const TextStyle(fontWeight: FontWeight.bold)),
                Text(MobileStrings.t(locale, 'receipt.eg10Body')),
              ],
            ),
          ),
        ),
      ],
    );
  }
}
