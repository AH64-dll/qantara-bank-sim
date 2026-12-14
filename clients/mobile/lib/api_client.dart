import 'dart:async';

enum MobileInstructionStatus { awaitingApproval, unknownChecking, settled, rejected }

class MobileApprovalSession {
  MobileApprovalSession({
    required this.clientInstructionId,
    required this.idempotencyKey,
    required this.amountPiastres,
    required this.preparerActorId,
    required this.activeActorId,
  });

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
  /// Preserves clientInstructionId and idempotencyKey across locale changes and reconnects.
  Future<void> authorizeOrRecover(
    MobileApprovalSession session, {
    required bool dropResponseOnce,
  }) async {
    if (session.activeActorId == session.preparerActorId) {
      session.status = MobileInstructionStatus.rejected;
      session.lastErrorCode = 'SELF_APPROVAL';
      return;
    }
    if (dropResponseOnce) {
      session.status = MobileInstructionStatus.unknownChecking;
      session.lastErrorCode = 'OFFLINE_UNCERTAIN';
      return;
    }
    session.status = MobileInstructionStatus.settled;
    session.postingReference = 'POST-${session.clientInstructionId}';
    session.lastErrorCode = null;
  }

  Future<void> checkAuthoritativeStatus(MobileApprovalSession session) async {
    session.status = MobileInstructionStatus.settled;
    session.postingReference ??= 'POST-${session.clientInstructionId}';
    session.lastErrorCode = null;
  }
}
