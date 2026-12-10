package uk.gov.hmcts.reform.rse.idam.simulator.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import uk.gov.hmcts.reform.rse.idam.simulator.controllers.domain.PinDetails;
import uk.gov.hmcts.reform.rse.idam.simulator.service.token.JwTokenGeneratorService;
import uk.gov.hmcts.reform.rse.idam.simulator.service.user.SimObject;
import uk.gov.hmcts.reform.rse.idam.simulator.service.user.UserService;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.Base64;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

@SuppressWarnings({"PMD.TooManyMethods", "PMD.LawOfDemeter"})
@Component
public class SimulatorService {

    private static final Logger LOG = LoggerFactory.getLogger(SimulatorService.class);
    public static final int PIN_LENGTH = 8;
    public static final int AUTH_CODE_LENGTH = 27;

    @Autowired
    private JwTokenGeneratorService jwTokenGenerator;

    @Autowired
    private UserService userService;

    // Browser sessions are signed rather than stored, so they survive the simulator restarting.
    @Value("${simulator.login.session-secret:rse-idam-simulator-session}")
    private String sessionSecret;

    private final Set<String> endedSessions = ConcurrentHashMap.newKeySet();
    // Every code not yet exchanged for a token. The user holds only the latest, so two logins by one user at once,
    // as tests that share a user make, would otherwise lose the first's code to the second.
    private final Map<String, IssuedCode> issuedCodes = new ConcurrentHashMap<>();

    // When each user last logged out; their sessions started before then are no longer honoured.
    private final Map<String, Long> loggedOutAt = new ConcurrentHashMap<>();

    @Value("${simulator.jwt.issuer}")
    private String issuer;

    @Value("${simulator.jwt.expiration}")
    private long tokenExpirationMs;

    public String generateAuthTokenFromCode(String code, String serviceId, String grantType) {
        SimObject user = checkUserInMemoryNotEmptyByCode(code);
        String token = generateAToken(user.getEmail(), serviceId, grantType);
        LOG.info("Oauth2 Token Generated {} for {}", token, user.getEmail());
        return token;
    }

    public String generateIdTokenFromCode(String code, String serviceId, String grantType) {
        SimObject user = checkUserInMemoryNotEmptyByCode(code);
        IssuedCode issued = issuedCodes.get(code);
        String nonce = issued == null ? user.getMostRecentNonce() : issued.nonce();
        return generateIdToken(user.getEmail(), serviceId, grantType, nonce);
    }

    public String generateIdToken(String username, String serviceId, String grantType, String nonce) {
        return jwTokenGenerator.generateToken(
            issuer,
            tokenExpirationMs,
            username,
            serviceId,
            grantType,
            JwTokenGeneratorService.ID_TOKEN,
            nonce
        );
    }

    public String generateAToken(String userName, String clientID, String grantType) {
        return jwTokenGenerator.generateToken(issuer, tokenExpirationMs, userName, clientID, grantType);
    }

    public boolean isIdTokenIssuedBySimulator(String token) {
        return jwTokenGenerator.isIdTokenIssuedBySimulator(token, issuer);
    }

    public String generateACachedToken(String userName, String clientID, String grantType) {
        Optional<SimObject> userInMemory = userService.getByEmail(userName);
        if (userInMemory.isEmpty()) {
            LOG.warn("No User for this userName " + userName
                         + ". Usually this happens because the user has not been added to the system"
                         + " by a post on testing-support/accounts");
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "Idam Simulator: No User for this userName " + userName
            );
        }
        String cachedToken = userInMemory.get().getMostRecentJwToken();
        if (!jwTokenGenerator.isUnexpiredAndSignedByCurrentKey(cachedToken, issuer)) {
            LOG.info("Token not existing, expired, not signed by the current key or from another issuer"
                         + " and will be regenerated");
            return jwTokenGenerator.generateToken(issuer, tokenExpirationMs, userName, clientID, grantType);
        }
        LOG.info("Use token in cache");
        return cachedToken;
    }

    public synchronized void saveUser(String userId, SimObject user) {
        userService.putSimObject(userId, user);
    }

    public synchronized void updateTokenInUser(String username, String token) {
        Optional<SimObject> userInMemory = checkUserInMemoryNotEmptyByUserName(username);
        SimObject user = userInMemory.get();
        user.setMostRecentJwToken(token);
        userService.putSimObject(user.getId(), user);
    }

    public synchronized void updateTokenInUserFromCode(String code, String token) {
        SimObject user = checkUserInMemoryNotEmptyByCode(code);
        user.setMostRecentJwToken(token);
        userService.putSimObject(user.getId(), user);
    }

    public synchronized void invalidateAuthCode(String code) {
        SimObject user = checkUserInMemoryNotEmptyByCode(code);
        issuedCodes.remove(code);
        // A later login's code and nonce are the user's latest, and are that login's to use.
        if (code.equalsIgnoreCase(user.getMostRecentCode())) {
            user.setMostRecentCode(null);
            user.setMostRecentNonce(null);
            userService.putSimObject(user.getId(), user);
        }
    }

    public Optional<SimObject> checkUserInMemoryNotEmptyByUserName(String username) {
        Optional<SimObject> userInMemory = userService.getByEmail(username);
        if (userInMemory.isEmpty()) {
            LOG.warn("User " + username + " not exiting");
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "Idam Simulator: User " + username + " not exiting"
            );
        }
        return userInMemory;
    }

    public Optional<SimObject> checkUserInMemoryNotEmptyByPin(String pin) {
        Optional<SimObject> userInMemory = userService.getByPin(pin);
        if (userInMemory.isEmpty()) {
            LOG.warn("User with pin " + pin + " not found");
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "Idam Simulator: User with pin " + pin + " not found"
            );
        }
        return userInMemory;
    }

    public SimObject checkUserInMemoryNotEmptyByCode(String code) {
        IssuedCode issued = issuedCodes.get(code);
        Optional<SimObject> userInMemory = issued == null
            ? userService.getByCode(code)
            : Optional.ofNullable(userService.getByUserId(issued.userId()));
        if (userInMemory.isEmpty()) {
            LOG.warn("No User for this code {}", code);
            throw new ResponseStatusException(
                HttpStatus.UNAUTHORIZED,
                "Idam Simulator: No User for this code " + code
            );
        }
        return userInMemory.get();
    }

    @Deprecated
    public String generateOauth2CodeFromUserName(String username) {
        return geAuthCodeFromUserName(username, null);
    }

    public synchronized String geAuthCodeFromUserName(String email, String nonce) {
        Optional<SimObject> userInMemory = checkUserInMemoryNotEmptyByUserName(email);
        String mostRecentCode = generateNewCode(userInMemory);
        SimObject user = userInMemory.get();
        user.setMostRecentNonce(nonce);
        userService.putSimObject(user.getId(), user);
        issuedCodes.put(mostRecentCode, new IssuedCode(user.getId(), nonce));
        return mostRecentCode;
    }

    public synchronized String generateOauth2CodeFromPin(String pin) {
        Optional<SimObject> userInMemory = checkUserInMemoryNotEmptyByPin(pin);
        return generateNewCode(userInMemory);
    }

    public synchronized PinDetails createPinDetails(String firstName, String lastName) {
        SimObject user = userService.getByName(firstName, lastName).get();
        String newPinCode = generateRandomString(PIN_LENGTH);
        user.setLastGeneratedPin(newPinCode);
        userService.putSimObject(user.getId(), user);
        PinDetails pin = new PinDetails();
        pin.setPin(newPinCode);
        pin.setUserId(user.getId());
        final String expiry = String.valueOf(java.sql.Timestamp.valueOf(LocalDateTime.now().minusHours(4)).getTime());
        pin.setExpiry(expiry);
        LOG.info("Simulator Pin Code generated {}", newPinCode);
        return pin;
    }

    public void checkUserHasBeenAuthenticateByBearerToken(String authorization) {
        if (!authorization.startsWith(SimObject.BEARER_)) {
            LOG.warn("Bearer must start by Bearer");
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Idam Simulator: Bearer must start by Bearer");
        }
        if (userService.getByJwToken(authorization).isEmpty()) {
            LOG.warn("User not authenticated");
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED, "Idam Simulator: User not authenticated");
        }
    }

    private String generateNewCode(Optional<SimObject> userInMemory) {
        String newCode = getNewAuthCode();
        SimObject user = userInMemory.get();
        user.setMostRecentCode(newCode);
        userService.putSimObject(user.getId(), user);
        issuedCodes.put(newCode, new IssuedCode(user.getId(), null));
        return newCode;
    }

    private record IssuedCode(String userId, String nonce) {
    }

    public String getNewAuthCode() {
        String newCode = generateRandomAlphanumeric(AUTH_CODE_LENGTH);
        LOG.info("Oauth2 new code generated {}", newCode);
        return newCode;
    }

    private String generateRandomString(int targetStringLength) {
        int leftLimit = 97; // letter 'a'
        int rightLimit = 122; // letter 'z'
        Random random = new Random();
        return random.ints(leftLimit, rightLimit + 1)
            .limit(targetStringLength)
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
            .toString();
    }

    private String generateRandomAlphanumeric(int targetStringLength) {
        int leftLimit = 48; // numeral '0'
        int rightLimit = 122; // letter 'z'
        Random random = new Random();

        return random.ints(leftLimit, rightLimit + 1)
            .filter(i -> (i <= 57 || i >= 65) && (i <= 90 || i >= 97))
            .limit(targetStringLength)
            .collect(StringBuilder::new, StringBuilder::appendCodePoint, StringBuilder::append)
            .toString();
    }

    public String getNewIdamSessionValue() {
        String newIdamSession = generateRandomAlphanumeric(64);
        LOG.info("New Idam Session Value generated {}", newIdamSession);
        return newIdamSession;
    }

    /**
     * Starts a browser session for a user who has logged in, so later logins in the same browser can skip the form.
     * The session names the user and is signed, so it stays valid if the simulator restarts.
     */
    public String createIdamSession(String username) {
        // The username goes last so that emails containing '|' still parse.
        String payload = System.currentTimeMillis() + "|" + generateRandomAlphanumeric(16) + "|" + username;
        return encode(payload.getBytes(StandardCharsets.UTF_8)) + "." + encode(sign(payload));
    }

    /**
     * The user a browser session belongs to, if the session is genuine, hasn't ended and the user still exists.
     */
    public Optional<String> getIdamSessionUser(String session) {
        if (session == null || endedSessions.contains(session)) {
            return Optional.empty();
        }
        String[] parts = session.split("\\.");
        if (parts.length != 2) {
            return Optional.empty();
        }
        try {
            String payload = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
            if (!MessageDigest.isEqual(sign(payload), Base64.getUrlDecoder().decode(parts[1]))) {
                return Optional.empty();
            }
            String[] fields = payload.split("\\|", 3);
            long startedAt = Long.parseLong(fields[0]);
            String username = fields[2];
            // Sessions last as long as the tokens the simulator issues, so a logout can't be undone for longer than
            // that by a restart forgetting it.
            if (System.currentTimeMillis() - startedAt > tokenExpirationMs
                || startedAt <= loggedOutAt.getOrDefault(username.toLowerCase(Locale.ROOT), 0L)) {
                return Optional.empty();
            }
            return Optional.of(username).filter(user -> userService.getByEmail(user).isPresent());
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            return Optional.empty();
        }
    }

    public void endIdamSession(String session) {
        if (session != null) {
            endedSessions.add(session);
        }
    }

    /**
     * Ends every browser session a user has started so far, e.g. when a service logs them out through
     * DELETE /session/{access_token} rather than /o/endSession.
     */
    public void endIdamSessions(String username) {
        loggedOutAt.put(username.toLowerCase(Locale.ROOT), System.currentTimeMillis());
    }

    private byte[] sign(String payload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(sessionSecret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return mac.doFinal(payload.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Unable to sign the IDAM session", e);
        }
    }

    private static String encode(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
