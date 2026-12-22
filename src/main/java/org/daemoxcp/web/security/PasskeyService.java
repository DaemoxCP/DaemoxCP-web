package org.daemoxcp.web.security;

import com.yubico.webauthn.AssertionRequest;
import com.yubico.webauthn.AssertionResult;
import com.yubico.webauthn.CredentialRepository;
import com.yubico.webauthn.FinishAssertionOptions;
import com.yubico.webauthn.FinishRegistrationOptions;
import com.yubico.webauthn.RegisteredCredential;
import com.yubico.webauthn.RegistrationResult;
import com.yubico.webauthn.RelyingParty;
import com.yubico.webauthn.StartAssertionOptions;
import com.yubico.webauthn.StartRegistrationOptions;
import com.yubico.webauthn.data.AuthenticatorSelectionCriteria;
import com.yubico.webauthn.data.ByteArray;
import com.yubico.webauthn.data.PublicKeyCredentialCreationOptions;
import com.yubico.webauthn.data.PublicKeyCredentialDescriptor;
import com.yubico.webauthn.data.RelyingPartyIdentity;
import com.yubico.webauthn.data.ResidentKeyRequirement;
import com.yubico.webauthn.data.UserIdentity;
import com.yubico.webauthn.data.UserVerificationRequirement;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * The panel's passkeys (WebAuthn), verified by the Yubico webauthn-server-core library.
 *
 * The previous version saved the attestation object in place of the public key and at login
 * did not verify the signature: it was enough to know a passkey's identifier (the login page
 * sent them to anyone) and write a clientDataJSON with the right challenge. Now:
 *  - registration extracts and saves the COSE public key, checking challenge, origin and rpId;
 *  - login verifies the signature with that key, the challenge (usable once, it expires in three
 *    minutes), the origin, the rpId, user verification (fingerprint or PIN) and the counter;
 *  - login does not ask for the username ("discoverable" passkey): nothing to guess, nothing
 *    that tells whether an account exists.
 *
 * rpId and origin come from the request (Host and scheme), which check_host has already checked:
 * a passkey registered for a name is valid only for that name, because the authenticator signs
 * the hash of the rpId.
 */
public final class PasskeyService {

    private PasskeyService() {}

    private static final java.util.logging.Logger LOGGER = java.util.logging.Logger.getLogger(PasskeyService.class.getName());

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long CEREMONY_MS = 180_000;
    private static final int MAX_PENDING = 500;
    /** Registrations, or confirmations, under way for one session at a time. */
    private static final int MAX_PER_SESSION = 5;
    /** A DNS name: passkeys do not work with an IP address as rpId. */
    private static final Pattern DNS_NAME = Pattern.compile("(?=.{1,253}$)([A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)(\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*");

    static LongSupplier clock = System::currentTimeMillis;

    public enum Kind { LOGIN, REGISTER, STEP_UP }

    /** A ceremony started and not yet completed. */
    record Pending(Kind kind, String rpId, String origin, long adminId, String sessionId,
                   AssertionRequest assertion, PublicKeyCredentialCreationOptions creation, long started) {}

    private static final Map<String, Pending> PENDING = new ConcurrentHashMap<>();

    /** A refusal said by the language key it carries: never an exception's text (rule r19). */
    public static class PasskeyException extends Exception {
        public PasskeyException(String key) { super(key); }

        /** The language key of the refusal. */
        public String key() { return getMessage(); }
    }

    public record Started(String requestId, String optionsJson) {}

    // ===================== rpId and origin =====================

    /** The rpId from the request: the Host name without the port, or null if it is not a DNS name. */
    public static String rpId(String hostHeader) {
        if (hostHeader == null) return null;
        String h = hostHeader.trim();
        if (h.startsWith("[")) return null;                       // IPv6 literal
        int colon = h.lastIndexOf(':');
        if (colon > 0) h = h.substring(0, colon);
        h = h.toLowerCase(java.util.Locale.ROOT);
        if (h.isEmpty() || h.matches("[0-9.]+") || !DNS_NAME.matcher(h).matches()) return null;
        return h;
    }

    /** The origin the browser writes in clientDataJSON: scheme + Host, port included. */
    public static String origin(boolean https, String hostHeader) {
        return (https ? "https://" : "http://") + hostHeader.trim().toLowerCase(java.util.Locale.ROOT);
    }

    private static RelyingParty relyingParty(String rpId, String origin) {
        return RelyingParty.builder()
                .identity(RelyingPartyIdentity.builder().id(rpId).name(org.daemoxcp.web.system.Product.NAME).build())
                .credentialRepository(REPOSITORY)
                .origins(Set.of(origin))
                .allowOriginPort(false)
                .allowOriginSubdomain(false)
                .validateSignatureCounter(true)
                .build();
    }

    // ===================== Cerimonie in sospeso =====================

    private static String newRequestId() {
        byte[] b = new byte[24];
        RANDOM.nextBytes(b);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(b);
    }

    /**
     * A ceremony kept for CEREMONY_MS. Sign-in ceremonies are anyone's (the sign-in page asks with no session): at
     * MAX_PENDING of them the oldest makes room, so a flood of anonymous requests can never refuse a new one. Until
     * 01/12/2026 one pool of 500 was shared by every kind and refused once full: anonymous requests filled it and
     * blocked every passkey sign-in, confirmation and registration (security review, F7). Registration and
     * confirmation belong to a signed-in session: at most MAX_PER_SESSION each, outside the anonymous pool.
     */
    private static synchronized void remember(String id, Pending p) throws PasskeyException {
        long now = clock.getAsLong();
        PENDING.entrySet().removeIf(e -> now - e.getValue().started() > CEREMONY_MS);
        boolean anonymous = p.kind() == Kind.LOGIN;
        java.util.function.Predicate<Pending> same = anonymous ? q -> q.kind() == Kind.LOGIN
                : q -> q.kind() == p.kind() && java.util.Objects.equals(q.sessionId(), p.sessionId());
        int most = anonymous ? MAX_PENDING : MAX_PER_SESSION;
        while (PENDING.values().stream().filter(same).count() >= most) {
            PENDING.entrySet().stream().filter(e -> same.test(e.getValue()))
                    .min(java.util.Comparator.comparingLong(e -> e.getValue().started()))
                    .ifPresent(e -> PENDING.remove(e.getKey()));
        }
        PENDING.put(id, p);
    }

    /** The ceremony, removed from the list (it is valid only once), if it was there and has not expired. */
    private static Pending take(String id, Kind kind) throws PasskeyException {
        Pending p = id == null ? null : PENDING.remove(id);
        if (p == null || p.kind() != kind || clock.getAsLong() - p.started() > CEREMONY_MS)
            throw new PasskeyException("server.passkey.expired");
        return p;
    }

    // ===================== Login =====================

    public static Started startLogin(String rpId, String origin) throws PasskeyException {
        if (rpId == null) throw new PasskeyException("server.passkey.needsDomain");
        try {
            AssertionRequest req = relyingParty(rpId, origin).startAssertion(StartAssertionOptions.builder()
                    .userVerification(UserVerificationRequirement.REQUIRED)
                    .timeout(CEREMONY_MS)
                    .build());
            String id = newRequestId();
            remember(id, new Pending(Kind.LOGIN, rpId, origin, -1, null, req, null, clock.getAsLong()));
            return new Started(id, req.toCredentialsGetJson());
        } catch (PasskeyException e) {
            throw e;
        } catch (Exception e) {
            throw new PasskeyException("server.passkey.failed");
        }
    }

    /** The administrator the passkey proves, after verifying the whole assertion. */
    public static AuthStore.Admin finishLogin(String requestId, String credentialJson) throws PasskeyException {
        Pending p = take(requestId, Kind.LOGIN);
        AssertionResult r = verifyAssertion(p, credentialJson);
        return AuthStore.adminByUserHandle(r.getCredential().getUserHandle())
                .orElseThrow(() -> {
                    LOGGER.info("Passkey assertion rejected: no administrator with this user handle");
                    return new PasskeyException("server.passkey.failed");
                });
    }

    private static AssertionResult verifyAssertion(Pending p, String credentialJson) throws PasskeyException {
        AssertionResult r;
        try {
            r = relyingParty(p.rpId(), p.origin()).finishAssertion(FinishAssertionOptions.builder()
                    .request(p.assertion())
                    .response(com.yubico.webauthn.data.PublicKeyCredential.parseAssertionResponseJson(credentialJson))
                    .build());
        } catch (Exception e) {
            // The reason in the log (no secret: type and message of the verification), a single message to the page
            LOGGER.info("Passkey assertion rejected: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            throw new PasskeyException("server.passkey.failed");
        }
        if (!r.isSuccess() || !r.isUserVerified()) {
            LOGGER.info("Passkey assertion rejected: success=" + r.isSuccess() + " userVerified=" + r.isUserVerified());
            throw new PasskeyException("server.passkey.failed");
        }
        AuthStore.passkeyUsed(r.getCredential().getCredentialId().getBase64Url(), r.getSignatureCount());
        return r;
    }

    // ===================== Registration =====================

    public static Started startRegistration(AuthStore.Admin admin, String sessionId, String rpId, String origin) throws PasskeyException {
        if (rpId == null) throw new PasskeyException("server.passkey.needsDomain");
        try {
            PublicKeyCredentialCreationOptions req = relyingParty(rpId, origin).startRegistration(StartRegistrationOptions.builder()
                    .user(UserIdentity.builder().name(admin.username()).displayName(admin.username()).id(admin.userHandleBytes()).build())
                    .authenticatorSelection(AuthenticatorSelectionCriteria.builder()
                            .residentKey(ResidentKeyRequirement.REQUIRED)
                            .userVerification(UserVerificationRequirement.REQUIRED)
                            .build())
                    .timeout(CEREMONY_MS)
                    .build());
            String id = newRequestId();
            remember(id, new Pending(Kind.REGISTER, rpId, origin, admin.id(), sessionId, null, req, clock.getAsLong()));
            return new Started(id, req.toCredentialsCreateJson());
        } catch (PasskeyException e) {
            throw e;
        } catch (Exception e) {
            throw new PasskeyException("server.passkey.failed");
        }
    }

    public static void finishRegistration(String requestId, String sessionId, String credentialJson, String name) throws PasskeyException {
        Pending p = take(requestId, Kind.REGISTER);
        if (!p.sessionId().equals(sessionId)) throw new PasskeyException("server.passkey.expired");
        RegistrationResult r;
        try {
            r = relyingParty(p.rpId(), p.origin()).finishRegistration(FinishRegistrationOptions.builder()
                    .request(p.creation())
                    .response(com.yubico.webauthn.data.PublicKeyCredential.parseRegistrationResponseJson(credentialJson))
                    .build());
        } catch (Exception e) {
            LOGGER.info("Passkey registration rejected: " + e.getClass().getSimpleName() + ": " + e.getMessage());
            throw new PasskeyException("server.passkey.failed");
        }
        String credentialId = r.getKeyId().getId().getBase64Url();
        if (!AuthStore.passkeysByCredentialId(credentialId).isEmpty()) throw new PasskeyException("server.passkey.duplicate");
        if (!AuthStore.addPasskey(p.adminId(), credentialId, r.getPublicKeyCose().getBase64Url(), r.getSignatureCount(),
                name, p.rpId(), p.creation().getUser().getId().getBase64Url()))
            throw new PasskeyException("server.common.saveFailed");
    }

    // ===================== Confirming an operation with the passkey =====================

    /** Asks the administrator to confirm with one of their passkeys (for example before deleting a database). */
    public static Started startStepUp(AuthStore.Admin admin, String sessionId, String rpId, String origin) throws PasskeyException {
        if (rpId == null) throw new PasskeyException("server.passkey.needsDomain");
        try {
            AssertionRequest req = relyingParty(rpId, origin).startAssertion(StartAssertionOptions.builder()
                    .username(admin.username())
                    .userVerification(UserVerificationRequirement.REQUIRED)
                    .timeout(CEREMONY_MS)
                    .build());
            String id = newRequestId();
            remember(id, new Pending(Kind.STEP_UP, rpId, origin, admin.id(), sessionId, req, null, clock.getAsLong()));
            return new Started(id, req.toCredentialsGetJson());
        } catch (PasskeyException e) {
            throw e;
        } catch (Exception e) {
            throw new PasskeyException("server.passkey.failed");
        }
    }

    /** True if the passkey belongs to that administrator and the assertion is valid for that session. */
    public static void finishStepUp(String requestId, String sessionId, long adminId, String credentialJson) throws PasskeyException {
        Pending p = take(requestId, Kind.STEP_UP);
        if (!p.sessionId().equals(sessionId) || p.adminId() != adminId) throw new PasskeyException("server.passkey.expired");
        AssertionResult r = verifyAssertion(p, credentialJson);
        Optional<AuthStore.Admin> who = AuthStore.adminByUserHandle(r.getCredential().getUserHandle());
        if (who.isEmpty() || who.get().id() != adminId) throw new PasskeyException("server.passkey.failed");
    }

    // ===================== The credentials, from the database =====================

    static final CredentialRepository REPOSITORY = new CredentialRepository() {
        @Override
        public Set<PublicKeyCredentialDescriptor> getCredentialIdsForUsername(String username) {
            return AuthStore.adminByUsername(username)
                    .map(a -> AuthStore.passkeysOf(a.id()).stream()
                            .map(pk -> PublicKeyCredentialDescriptor.builder().id(bytes(pk.credentialId())).build())
                            .collect(Collectors.toSet()))
                    .orElse(Set.of());
        }

        @Override
        public Optional<ByteArray> getUserHandleForUsername(String username) {
            return AuthStore.adminByUsername(username).map(AuthStore.Admin::userHandleBytes);
        }

        @Override
        public Optional<String> getUsernameForUserHandle(ByteArray userHandle) {
            return AuthStore.adminByUserHandle(userHandle).map(AuthStore.Admin::username);
        }

        @Override
        public Optional<RegisteredCredential> lookup(ByteArray credentialId, ByteArray userHandle) {
            return lookupAll(credentialId).stream().filter(c -> c.getUserHandle().equals(userHandle)).findFirst();
        }

        @Override
        public Set<RegisteredCredential> lookupAll(ByteArray credentialId) {
            return AuthStore.passkeysByCredentialId(credentialId.getBase64Url()).stream()
                    .map(pk -> RegisteredCredential.builder()
                            .credentialId(bytes(pk.credentialId()))
                            .userHandle(bytes(pk.userHandle()))
                            .publicKeyCose(bytes(pk.publicKeyCose()))
                            .signatureCount(pk.signCount())
                            .build())
                    .collect(Collectors.toSet());
        }
    };

    private static ByteArray bytes(String b64url) {
        try { return ByteArray.fromBase64Url(b64url); } catch (Exception e) { throw new IllegalStateException(e); }
    }
}
