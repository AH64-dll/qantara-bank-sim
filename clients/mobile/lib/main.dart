import 'package:flutter/material.dart';
import 'i18n.dart';
import 'screens/corporate_approval_screen.dart';
import 'screens/personal_screen.dart';
import 'tokens.dart';

void main() {
  runApp(const QantaraMobileApp());
}

class QantaraMobileApp extends StatefulWidget {
  const QantaraMobileApp({super.key});

  @override
  State<QantaraMobileApp> createState() => _QantaraMobileAppState();
}

class _QantaraMobileAppState extends State<QantaraMobileApp> {
  String _locale = 'en';
  int _tab = 0;
  bool _largeScale = false;

  @override
  Widget build(BuildContext context) {
    final isAr = _locale == 'ar';
    return MaterialApp(
      title: MobileStrings.t(_locale, 'brand.name'),
      theme: ThemeData(
        scaffoldBackgroundColor: QantaraTokens.surfaceCanvas,
        colorSchemeSeed: QantaraTokens.brandPrimary,
      ),
      home: Directionality(
        textDirection: isAr ? TextDirection.rtl : TextDirection.ltr,
        child: MediaQuery(
          data: MediaQuery.of(context).copyWith(
            textScaler: TextScaler.linear(_largeScale ? QantaraTokens.largeScaleMultiplier : 1.0),
          ),
          child: Scaffold(
            appBar: AppBar(
              title: Text(MobileStrings.t(_locale, 'environment.simulated')),
              actions: [
                TextButton(
                  onPressed: () => setState(() => _largeScale = !_largeScale),
                  child: const Text('1.3x'),
                ),
                TextButton(
                  onPressed: () => setState(() => _locale = isAr ? 'en' : 'ar'),
                  child: Text(isAr ? 'EN' : 'AR'),
                ),
              ],
            ),
            body: _tab == 0
                ? PersonalBankingScreen(locale: _locale)
                : CorporateApprovalScreen(locale: _locale),
            bottomNavigationBar: BottomNavigationBar(
              currentIndex: _tab,
              onTap: (idx) => setState(() => _tab = idx),
              items: [
                BottomNavigationBarItem(
                  icon: const Icon(Icons.account_balance_wallet),
                  label: MobileStrings.t(_locale, 'personal.tab'),
                ),
                BottomNavigationBarItem(
                  icon: const Icon(Icons.verified_user),
                  label: MobileStrings.t(_locale, 'corporate.tab'),
                ),
              ],
            ),
          ),
        ),
      ),
    );
  }
}
