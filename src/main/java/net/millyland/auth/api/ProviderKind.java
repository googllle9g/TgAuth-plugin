package net.millyland.auth.api;

/**
 * What kind of account a {@link LoginProvider} proves. TgAuth's {@code auth.require-messenger-auth} option uses
 * it: when it is on, every player must have at least one {@link #MESSENGER} method linked (Telegram counts as one).
 */
public enum ProviderKind {
    /**
     * A chat account of a person, reachable on their phone (Discord, Matrix, ...). The default. Telegram is
     * always a messenger.
     */
    MESSENGER,
    /**
     * Anything that is not a messenger account, for example a TOTP authenticator app or a hardware key. With
     * {@code auth.require-messenger-auth} on it is shown locked to new players (they first link a messenger) and
     * can only be added later with {@code /add-auth-method}.
     */
    NON_MESSENGER
}
