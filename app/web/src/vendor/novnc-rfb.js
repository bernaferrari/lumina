/**
 * Vendored @novnc/novnc v1.5.0 RFB entry point.
 *
 * The bundle's module shape is `{ __esModule, default: { default: RFB } }`
 * (Rollup's interop of the upstream CommonJS build). This shim flattens it so
 * a default import (static or dynamic) of this module always yields the RFB
 * class itself.
 */
import novncExports from "./novnc-rfb-bundle.js";

const RFB = novncExports?.default ?? novncExports;

export default RFB;
