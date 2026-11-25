/** Ambient type declaration for the vendored noVNC 1.7.0 RFB default export. */
declare class RFB {
  constructor(target: Element, urlOrChannel: string | WebSocket | object, options?: {
    credentials?: { password?: string; username?: string; target?: string };
    shared?: boolean;
    wsProtocols?: string[];
  });
  scaleViewport: boolean;
  resizeSession: boolean;
  showDotCursor: boolean;
  background: string;
  clipViewport: boolean;
  viewOnly: boolean;
  focus(): void;
  disconnect(): void;
  sendCredentials(credentials: { password?: string; username?: string; target?: string }): void;
  addEventListener(type: string, listener: (event: any) => void): void;
  removeEventListener(type: string, listener: (event: any) => void): void;
}

export default RFB;
