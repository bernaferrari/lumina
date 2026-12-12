/**
 * Typed error classes for the Lumina web viewer/host.
 *
 * Every error carries a descriptive `message` and a distinct `name`, so callers
 * can branch on `instanceof` (or `error.name`) instead of parsing strings.
 * The standard `cause` option is forwarded to `Error` for error-chaining, and
 * structured context (URL, status, codec) is exposed as own properties so
 * diagnostics can be built without re-parsing the message.
 *
 * @module web/errors
 */

/**
 * Thrown when a network connection or relay request fails — DNS errors,
 * non-OK HTTP statuses, transport failures, etc.
 *
 * Carries the request URL and HTTP status (when known) so callers can build
 * precise diagnostics.
 */
export class ConnectionError extends Error {
  /**
   * @param {string} message Human-readable description of the failure.
   * @param {object} [detail]
   * @param {string} [detail.url]    Request URL that failed.
   * @param {number} [detail.status] HTTP status code, if a response was received.
   * @param {unknown} [detail.cause] Underlying error, if any.
   */
  constructor(message, { url, status, cause } = {}) {
    super(message, cause !== undefined ? { cause } : undefined);
    this.name = "ConnectionError";
    if (url !== undefined) this.url = url;
    if (status !== undefined) this.status = status;
  }
}

/**
 * Thrown when a credential, token, or password is missing, malformed, or
 * rejected by the relay (typically HTTP 401/403).
 */
export class AuthenticationError extends Error {
  /**
   * @param {string} message Human-readable description.
   * @param {object} [detail]
   * @param {number} [detail.status] HTTP status code (typically 401 or 403).
   * @param {unknown} [detail.cause] Underlying error, if any.
   */
  constructor(message, { status, cause } = {}) {
    super(message, cause !== undefined ? { cause } : undefined);
    this.name = "AuthenticationError";
    if (status !== undefined) this.status = status;
  }
}

/** An incompatible handshake requires an update on the endpoints. */
export class ProtocolVersionError extends Error {
  constructor() {
    super("Update Lumina on both devices to establish this secure connection.");
    this.name = "ProtocolVersionError";
  }
}

/**
 * Thrown when a video/audio codec is unavailable, unsupported by the browser,
 * or fails to encode/decode a frame.
 */
export class CodecError extends Error {
  /**
   * @param {string} message Human-readable description.
   * @param {object} [detail]
   * @param {string} [detail.codec] Codec string or label that failed.
   * @param {unknown} [detail.cause] Underlying error, if any.
   */
  constructor(message, { codec, cause } = {}) {
    super(message, cause !== undefined ? { cause } : undefined);
    this.name = "CodecError";
    if (codec !== undefined) this.codec = codec;
  }
}
