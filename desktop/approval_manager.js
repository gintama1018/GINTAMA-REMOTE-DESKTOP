/**
 * Desktop Approval Request State Machine (Phase 1 -> Phase 3 modularized)
 * Manages pending hook requests, monotonic deadlines, delivery grace deferral,
 * canonical SHA-256 digests, ECDSA decision verification, and policy grants.
 */

const crypto = require('crypto');
const cryptoCore = require('./crypto_core');
const policyEngine = require('./policy_engine');
const auditLog = require('./audit_log');
const logger = require('./logger');
const { isSafeReadOnlyCommand } = require('./action_registry');

function createApprovalManager(deps) {
  const {
    config,
    allowPushWake,
    pairingsMap,
    getActivePhoneId,
    getFailDeferDecision,
    isRelayReady,
    isPhoneOnline,
    sendToPeer,
    timingSafeEqualStr
  } = deps;

  const pendingRequests = new Map();

  function sendApprovalAck(toDeviceId, rid, state) {
    sendToPeer(toDeviceId, { t: 'approval.ack', rid, body: { state } }, { cls: 'control', ttlS: 30 });
  }

  /**
   * Process an incoming PreToolUse /hook invocation through allowlist, policy engine,
   * and E2EE phone confirmation with fast receipt deferral.
   */
  function handleHookInvocation(payload, callback) {
    const toolName = payload.toolCall?.name || 'unknown';
    const args = payload.toolCall?.args || {};
    const cwd = payload.cwd || '';
    const workspace = payload.workspacePaths?.[0] || '';
    const command = args.CommandLine || JSON.stringify(args);
    const risk = policyEngine.analyzeCommandRisk({ tool: toolName, command, args, cwd, workspace });

    logger.info('Hook', `Intercepted tool=${toolName} risk=${risk.level}`, { command });

    if (risk.level !== 'high' && isSafeReadOnlyCommand(toolName, args)) {
      auditLog.appendAuditEvent({ type: 'approval', actor: 'allowlist', summary: command, risk: risk.level, outcome: 'auto_approved_allowlist' });
      logger.info('Hook', 'Auto-approved read-only allowlisted command');
      return callback({ decision: 'auto_approve', reason: 'Read-only allowlisted command' });
    }

    const policyDecision = policyEngine.evaluatePolicy({ tool: toolName, command, cwd, workspace, risk });
    if (policyDecision.action === 'deny') {
      auditLog.appendAuditEvent({ type: 'approval', actor: 'policy', summary: command, risk: risk.level, outcome: 'denied_rule' });
      logger.warn('Policy', `Auto-denied by rule "${policyDecision.rule.pattern}"`);
      return callback({ decision: 'deny', reason: `Blocked by auto-deny rule (${policyDecision.rule.pattern})` });
    }
    if (policyDecision.action === 'auto_approve') {
      auditLog.appendAuditEvent({ type: 'approval', actor: policyDecision.grant.id, summary: command, risk: risk.level, outcome: 'auto_approved_grant' });
      logger.info('Policy', `Auto-approved by scoped grant ${policyDecision.grant.id} (${policyDecision.grant.pattern})`);
      return callback({ decision: 'auto_approve', reason: `Scoped grant (${policyDecision.grant.pattern})` });
    }

    const targetPhone = getActivePhoneId();
    if (!isRelayReady()) {
      auditLog.appendAuditEvent({ type: 'approval', actor: 'desktop', summary: command, risk: risk.level, outcome: 'deferred_relay_offline' });
      logger.warn('Hook', `Relay offline -> failMode=${config.failMode}`);
      return callback({ decision: getFailDeferDecision(), reason: 'Remote bridge offline' });
    }
    if (!targetPhone || !pairingsMap[targetPhone]) {
      auditLog.appendAuditEvent({ type: 'approval', actor: 'desktop', summary: command, risk: risk.level, outcome: 'deferred_unpaired' });
      logger.warn('Hook', `No paired phone configured -> failMode=${config.failMode}`);
      return callback({ decision: getFailDeferDecision(), reason: 'No paired phone' });
    }
    if (!isPhoneOnline() && !allowPushWake) {
      auditLog.appendAuditEvent({ type: 'approval', actor: 'desktop', summary: command, risk: risk.level, outcome: 'deferred_phone_offline' });
      logger.warn('Hook', `Phone offline -> failMode=${config.failMode}`);
      return callback({ decision: getFailDeferDecision(), reason: 'Phone offline' });
    }

    const rid = 'req_' + crypto.randomBytes(16).toString('hex');
    const deadlineNs = process.hrtime.bigint() + BigInt(config.approvalTimeoutMs) * 1000000n;
    const expMs = Date.now() + config.approvalTimeoutMs;
    const digest = cryptoCore.computeDecisionDigest({ tool: toolName, args, cwd, workspace, rid });

    const payloadBody = {
      t: 'approval.request',
      rid,
      body: {
        digest,
        exp: expMs,
        tool: toolName,
        command,
        args,
        cwd,
        workspace,
        conversation: payload.conversationId || '',
        remaining_ms: config.approvalTimeoutMs,
        risk: {
          level: risk.level,
          score: risk.score,
          reasons: risk.reasons,
          highlights: risk.highlights,
          outsideWorkspace: risk.outsideWorkspace,
          grantEligible: risk.grantEligible,
          grantPrefix: risk.grantPrefix
        }
      }
    };

    let deliveryTimer = null;
    if (config.deliveryGraceMs > 0) {
      deliveryTimer = setTimeout(() => {
        const item = pendingRequests.get(rid);
        if (item && !item.delivered) {
          pendingRequests.delete(rid);
          if (item.timeoutTimer) clearTimeout(item.timeoutTimer);
          auditLog.appendAuditEvent({ type: 'approval', rid, actor: 'desktop', summary: item.command, risk: item.risk?.level, outcome: 'deferred_no_receipt', digest: item.digest });
          logger.warn('Hook', `No phone receipt within ${config.deliveryGraceMs}ms for ${rid.slice(0, 12)} -> failing open safely (${config.failMode})`);
          callback({ decision: getFailDeferDecision(), reason: `Phone unresponsive (${Math.round(config.deliveryGraceMs / 1000)}s delivery receipt timeout)` });
          sendToPeer(targetPhone, { t: 'approval.cancel', rid, body: { reason: 'no_receipt' } }, { cls: 'control', ttlS: 30, noQueue: true });
        }
      }, config.deliveryGraceMs);
    }

    const timeoutTimer = setTimeout(() => {
      const item = pendingRequests.get(rid);
      if (item) {
        pendingRequests.delete(rid);
        if (item.deliveryTimer) clearTimeout(item.deliveryTimer);
        auditLog.appendAuditEvent({ type: 'approval', rid, actor: 'desktop', summary: item.command, risk: item.risk?.level, outcome: 'deferred_timeout', digest: item.digest });
        logger.warn('Hook', `Request ${rid.slice(0, 12)} expired -> failMode=${config.failMode}`);
        callback({ decision: getFailDeferDecision(), reason: 'Remote approval timed out' });
        sendToPeer(targetPhone, { t: 'approval.expired', rid }, { cls: 'control', ttlS: 30 });
      }
    }, config.approvalTimeoutMs);

    pendingRequests.set(rid, {
      resolve: callback,
      digest,
      deadlineNs,
      timeoutTimer,
      deliveryTimer,
      delivered: false,
      targetPhone,
      command,
      tool: toolName,
      cwd,
      workspace,
      risk
    });

    const sent = sendToPeer(targetPhone, payloadBody, {
      cls: 'interactive',
      ttlS: Math.round(config.approvalTimeoutMs / 1000),
      push: true
    });

    if (!sent) {
      clearTimeout(timeoutTimer);
      if (deliveryTimer) clearTimeout(deliveryTimer);
      pendingRequests.delete(rid);
      return callback({ decision: getFailDeferDecision(), reason: 'Failed to send over relay' });
    }
  }

  function handleApprovalReceipt(rid) {
    if (!rid) return;
    const item = pendingRequests.get(rid);
    if (item && !item.delivered) {
      item.delivered = true;
      if (item.deliveryTimer) {
        clearTimeout(item.deliveryTimer);
        item.deliveryTimer = null;
      }
      logger.info('Approval', `Phone receipt confirmed for ${rid.slice(0, 12)}`);
    }
  }

  function handleApprovalDecision(fromPhoneId, payload) {
    const rid = payload.rid;
    const body = payload.body || {};
    const decision = body.decision;

    if (!rid || (decision !== 'allow' && decision !== 'deny')) {
      return sendApprovalAck(fromPhoneId, rid || '', 'invalid');
    }

    const item = pendingRequests.get(rid);
    if (!item) {
      return sendApprovalAck(fromPhoneId, rid, 'unknown');
    }

    pendingRequests.delete(rid);
    if (item.timeoutTimer) clearTimeout(item.timeoutTimer);
    if (item.deliveryTimer) clearTimeout(item.deliveryTimer);

    if (process.hrtime.bigint() > item.deadlineNs || (body.exp && Date.now() > Number(body.exp))) {
      item.resolve({ decision: getFailDeferDecision(), reason: 'Approval expired' });
      auditLog.appendAuditEvent({ type: 'approval', rid, actor: fromPhoneId, summary: item.command, risk: item.risk?.level, outcome: 'expired', digest: item.digest });
      logger.warn('Approval', `Expired approval decision for ${rid.slice(0, 12)}`);
      return sendApprovalAck(fromPhoneId, rid, 'expired');
    }

    if (decision === 'deny') {
      item.resolve({ decision: 'deny', reason: 'Denied remotely from paired phone' });
      auditLog.appendAuditEvent({ type: 'approval', rid, actor: fromPhoneId, summary: item.command, risk: item.risk?.level, outcome: 'denied_remote', digest: item.digest });
      if (body.createDenyRule === true && typeof body.denyPattern === 'string' && body.denyPattern.trim()) {
        try {
          const rule = policyEngine.addDenyRule({ pattern: body.denyPattern.trim(), matchType: 'prefix', note: 'Created on Deny from phone' });
          auditLog.appendAuditEvent({ type: 'policy', rid, actor: fromPhoneId, summary: `Added deny rule: ${rule.pattern}`, outcome: 'deny_rule_added' });
        } catch {}
      }
      logger.info('Approval', `Denied request ${rid.slice(0, 12)}`);
      return sendApprovalAck(fromPhoneId, rid, 'accepted');
    }

    if (!timingSafeEqualStr(String(body.digest || ''), item.digest)) {
      auditLog.appendAuditEvent({ type: 'security', rid, actor: fromPhoneId, summary: item.command, risk: item.risk?.level, outcome: 'digest_mismatch', digest: item.digest });
      logger.warn('Security', `Digest mismatch on Allow for ${rid.slice(0, 12)}!`);
      item.resolve({ decision: getFailDeferDecision(), reason: 'Digest mismatch rejected' });
      return sendApprovalAck(fromPhoneId, rid, 'digest_mismatch');
    }

    const senderPeer = pairingsMap[fromPhoneId];
    const validSig = cryptoCore.verifyDecisionSignature({
      rid,
      digest: item.digest,
      decision: 'allow',
      expMs: body.exp,
      phoneId: fromPhoneId,
      sigB64: body.sig,
      phoneDecisionPubPem: senderPeer?.phoneDecisionPubPem
    });

    if (!validSig) {
      auditLog.appendAuditEvent({ type: 'security', rid, actor: fromPhoneId, summary: item.command, risk: item.risk?.level, outcome: 'rejected_bad_sig', digest: item.digest });
      logger.warn('Security', `Invalid or missing hardware biometric signature on Allow for ${rid.slice(0, 12)}!`);
      item.resolve({ decision: getFailDeferDecision(), reason: 'Invalid biometric cryptographic signature' });
      return sendApprovalAck(fromPhoneId, rid, 'bad_sig');
    }

    let grantNote = '';
    if (body.grant && typeof body.grant === 'object' && item.risk?.grantEligible) {
      try {
        const g = policyEngine.createScopedGrant({
          pattern: item.command,
          scope: body.grant.scope === 'exact' ? 'exact' : 'prefix',
          workspace: item.workspace || item.cwd || '',
          minutes: Number(body.grant.minutes) || 10,
          createdBy: fromPhoneId,
          risk: item.risk
        });
        grantNote = ` + grant ${g.pattern} (${g.minutes}m)`;
        auditLog.appendAuditEvent({ type: 'policy', rid, actor: fromPhoneId, summary: `Grant ${g.pattern} (${g.minutes}m)`, risk: item.risk?.level, outcome: 'grant_created' });
      } catch (err) {
        logger.warn('Policy', `Ignored grant request: ${err.message}`);
      }
    }

    item.resolve({ decision: 'auto_approve', reason: 'Biometric ECDSA verified approval' + grantNote });
    auditLog.appendAuditEvent({ type: 'approval', rid, actor: fromPhoneId, summary: item.command, risk: item.risk?.level, outcome: 'approved_biometric', digest: item.digest });
    logger.info('Approval', `Verified cryptographic Allow for ${rid.slice(0, 12)}${grantNote}`);
    return sendApprovalAck(fromPhoneId, rid, 'accepted');
  }

  function expireStaleOnWake() {
    const nowNs = process.hrtime.bigint();
    for (const [rid, item] of pendingRequests.entries()) {
      if (nowNs > item.deadlineNs) {
        pendingRequests.delete(rid);
        if (item.timeoutTimer) clearTimeout(item.timeoutTimer);
        if (item.deliveryTimer) clearTimeout(item.deliveryTimer);
        item.resolve({ decision: getFailDeferDecision(), reason: 'Approval expired while PC slept' });
      }
    }
  }

  return {
    pendingRequests,
    sendApprovalAck,
    handleHookInvocation,
    handleApprovalReceipt,
    handleApprovalDecision,
    expireStaleOnWake
  };
}

module.exports = { createApprovalManager };
