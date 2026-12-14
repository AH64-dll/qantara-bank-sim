enum MoneyErrorCode {
  empty,
  ambiguousSeparator,
  mixedScript,
  tooManyDecimals,
  nonPositive,
  invalidCharacters,
  overflow,
}

class MoneyNormalizationResult {
  const MoneyNormalizationResult.ok({
    required this.piastres,
    required this.isArabicIndic,
  })  : ok = true,
        errorCode = null;

  const MoneyNormalizationResult.err(this.errorCode)
      : ok = false,
        piastres = null,
        isArabicIndic = false;

  final bool ok;
  final BigInt? piastres;
  final bool isArabicIndic;
  final MoneyErrorCode? errorCode;
}

class EgpMoney {
  EgpMoney._();

  static final BigInt maxInt64 = BigInt.parse('9223372036854775807');
  static const String _arabicDigits = '٠١٢٣٤٥٦٧٨٩';

  static String _toWesternDigits(String input) {
    final sb = StringBuffer();
    for (final rune in input.runes) {
      final ch = String.fromCharCode(rune);
      final idx = _arabicDigits.indexOf(ch);
      sb.write(idx >= 0 ? idx.toString() : ch);
    }
    return sb.toString();
  }

  static String _toArabicDigits(String input) {
    final sb = StringBuffer();
    for (final code in input.codeUnits) {
      if (code >= 48 && code <= 57) {
        sb.write(_arabicDigits[code - 48]);
      } else {
        sb.writeCharCode(code);
      }
    }
    return sb.toString();
  }

  static MoneyNormalizationResult normalize(String raw) {
    final trimmed = raw.trim();
    if (trimmed.isEmpty) {
      return const MoneyNormalizationResult.err(MoneyErrorCode.empty);
    }
    final hasWesternDigit = RegExp(r'[0-9]').hasMatch(trimmed);
    final hasArabicDigit = RegExp(r'[٠-٩]').hasMatch(trimmed);
    final hasWesternSep = RegExp(r'[,.]').hasMatch(trimmed);
    final hasArabicSep = RegExp(r'[٬٫]').hasMatch(trimmed);

    if ((hasWesternDigit && hasArabicDigit) ||
        (hasWesternSep && hasArabicSep) ||
        (hasArabicDigit && hasWesternSep) ||
        (hasWesternDigit && hasArabicSep)) {
      return const MoneyNormalizationResult.err(MoneyErrorCode.mixedScript);
    }
    if (!hasWesternDigit && !hasArabicDigit) {
      return const MoneyNormalizationResult.err(MoneyErrorCode.invalidCharacters);
    }

    final isArabic = hasArabicDigit;
    final thousandsSep = isArabic ? '٬' : ',';
    final decimalSep = isArabic ? '٫' : '.';
    final allowed = isArabic ? RegExp(r'^[٠-٩٬٫]+$') : RegExp(r'^[0-9,.]+$');
    if (!allowed.hasMatch(trimmed)) {
      return const MoneyNormalizationResult.err(MoneyErrorCode.invalidCharacters);
    }

    final parts = trimmed.split(decimalSep);
    if (parts.length > 2 || parts[0].isEmpty) {
      return const MoneyNormalizationResult.err(MoneyErrorCode.ambiguousSeparator);
    }
    final intRaw = parts[0];
    final fracRaw = parts.length == 2 ? parts[1] : null;
    if (fracRaw != null) {
      if (fracRaw.isEmpty || fracRaw.contains(thousandsSep)) {
        return const MoneyNormalizationResult.err(MoneyErrorCode.ambiguousSeparator);
      }
      if (fracRaw.length > 2) {
        return const MoneyNormalizationResult.err(MoneyErrorCode.tooManyDecimals);
      }
    }

    if (intRaw.contains(thousandsSep)) {
      final groups = intRaw.split(thousandsSep);
      if (groups[0].isEmpty || groups[0].length > 3 || groups[0].startsWith('0') || groups[0].startsWith('٠')) {
        return const MoneyNormalizationResult.err(MoneyErrorCode.ambiguousSeparator);
      }
      for (var i = 1; i < groups.length; i++) {
        if (groups[i].length != 3) {
          return const MoneyNormalizationResult.err(MoneyErrorCode.ambiguousSeparator);
        }
      }
    }

    final cleanInt = _toWesternDigits(intRaw.replaceAll(thousandsSep, ''));
    final cleanFrac = fracRaw == null ? '00' : _toWesternDigits(fracRaw).padRight(2, '0');
    final piastres = BigInt.parse(cleanInt) * BigInt.from(100) + BigInt.parse(cleanFrac);
    if (piastres <= BigInt.zero) {
      return const MoneyNormalizationResult.err(MoneyErrorCode.nonPositive);
    }
    if (piastres > maxInt64) {
      return const MoneyNormalizationResult.err(MoneyErrorCode.overflow);
    }
    return MoneyNormalizationResult.ok(piastres: piastres, isArabicIndic: isArabic);
  }

  static String format(BigInt piastres, {required bool arabic}) {
    final neg = piastres < BigInt.zero;
    final abs = neg ? -piastres : piastres;
    final pounds = (abs ~/ BigInt.from(100)).toString();
    final rem = (abs % BigInt.from(100)).toString().padLeft(2, '0');
    final tSep = arabic ? '٬' : ',';
    final dSep = arabic ? '٫' : '.';
    final grouped = StringBuffer();
    for (var i = 0; i < pounds.length; i++) {
      final remLen = pounds.length - i;
      if (i > 0 && remLen % 3 == 0) grouped.write(tSep);
      grouped.write(arabic ? _toArabicDigits(pounds[i]) : pounds[i]);
    }
    final fracStr = arabic ? _toArabicDigits(rem) : rem;
    final prefix = neg ? '-' : '';
    final unit = arabic ? 'ج.م' : 'EGP';
    return '$prefix${grouped.toString()}$dSep$fracStr $unit';
  }
}
