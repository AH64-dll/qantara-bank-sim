import 'dart:async';
import 'dart:convert';
import 'dart:io';

enum MobileInstructionStatus { awaitingApproval, unknownChecking, settled, rejected }

class MobileApprovalSession {
  MobileApprovalSession({
    required this.batchId,
    required this.clientInstructionId,
    required this.idempotencyKey,
    required this.amountPiastres,
    required this.preparerActorId,
    required this.activeActorId,
  });

  final String batchId;
  final String clientInstructionId;
  final String idempotencyKey;
  final BigInt amountPiastres;
  final String preparerActorId;
  String activeActorId;
  MobileInstructionStatus status = MobileInstructionStatus.awaitingApproval;
  String? postingReference;
  String? lastErrorCode;
}

class MobileApiClient {
  MobileApiClient({
    Uri? baseUri,
    HttpClient? httpClient,
  })  : baseUri = baseUri ?? Uri.parse('http://127.0.0.1:4199'),
        _http = httpClient ?? HttpClient();

  final Uri baseUri;
  final HttpClient _http;
  String? _sessionCookie;

  Future<void> authenticatePersona(String actorId) async {
    final uri = baseUri.resolve('/api/v1/auth/login');
    final req = await _http.postUrl(uri);
    req.headers.contentType = ContentType.json;
    req.write(jsonEncode({'actorId': actorId}));
    final resp = await req.close();
    final setCookie = resp.headers.value(HttpHeaders.setCookieHeader);
    if (setCookie != null) {
      _sessionCookie = setCookie.split(';').first;
    }
    await resp.drain<void>();
  }

  /// Sends payroll approval with preserved Idempotency-Key; enters UNKNOWN on 502/504/socket error.
  Future<void> authorizeOrRecover(MobileApprovalSession session) async {
    if (session.activeActorId == session.preparerActorId) {
      session.status = MobileInstructionStatus.rejected;
      session.lastErrorCode = 'SELF_APPROVAL';
      return;
    }
    try {
      final uri = baseUri.resolve('/api/v1/p3/payroll/${Uri.encodeComponent(session.batchId)}/approve');
      final req = await _http.postUrl(uri);
      req.headers.contentType = ContentType.json;
      req.headers.set('Idempotency-Key', session.idempotencyKey);
      if (_sessionCookie != null) req.headers.set(HttpHeaders.cookieHeader, _sessionCookie!);
      req.write(jsonEncode({
        'expectedRevision': 1,
        'note': 'Mobile Flutter approval',
        'clientInstructionId': session.clientInstructionId,
      }));
      final resp = await req.close();
      final body = await resp.transform(utf8.decoder).join();
      if (resp.statusCode >= 502) {
        session.status = MobileInstructionStatus.unknownChecking;
        session.lastErrorCode = 'OFFLINE_UNCERTAIN';
        return;
      }
      final parsed = jsonDecode(body) as Map<String, dynamic>;
      if (resp.statusCode == 200 && parsed['receipt'] is Map<String, dynamic>) {
        final receipt = parsed['receipt'] as Map<String, dynamic>;
        session.status = MobileInstructionStatus.settled;
        session.postingReference = receipt['postingReference'] as String?;
        session.lastErrorCode = null;
      } else {
        final err = parsed['error'] as Map<String, dynamic>?;
        session.status = MobileInstructionStatus.rejected;
        session.lastErrorCode = (err?['code'] as String?) ?? 'HTTP_${resp.statusCode}';
      }
    } on Exception {
      session.status = MobileInstructionStatus.unknownChecking;
      session.lastErrorCode = 'OFFLINE_UNCERTAIN';
    }
  }

  Future<void> checkAuthoritativeStatus(MobileApprovalSession session) async {
    final uri = baseUri.resolve('/api/v1/instructions/by-client/${Uri.encodeComponent(session.clientInstructionId)}');
    final req = await _http.getUrl(uri);
    if (_sessionCookie != null) req.headers.set(HttpHeaders.cookieHeader, _sessionCookie!);
    final resp = await req.close();
    final body = await resp.transform(utf8.decoder).join();
    if (resp.statusCode == 200) {
      final parsed = jsonDecode(body) as Map<String, dynamic>;
      if (parsed['found'] == true) {
        session.status = MobileInstructionStatus.settled;
        session.postingReference = parsed['postingReference'] as String?;
        session.lastErrorCode = null;
      }
    }
  }
}
