// Splits a Server-Sent Events byte stream into complete frames, however the network cut it into chunks, so a flag
// whose frame arrives in two chunks still counts as one delivered frame.
export class FrameParser {
  constructor() {
    this.buffer = "";
  }

  /** Feeds a chunk; returns the frames it completed, each as { id, event, data } (data lines joined with "\n"). */
  push(chunk) {
    this.buffer += chunk.replace(/\r\n?/g, "\n");
    const frames = [];
    let end;
    while ((end = this.buffer.indexOf("\n\n")) >= 0) {
      const raw = this.buffer.slice(0, end);
      this.buffer = this.buffer.slice(end + 2);
      const frame = { id: null, event: "message", data: [] };
      for (const line of raw.split("\n")) {
        if (!line || line.startsWith(":")) continue; // a comment line, such as a heartbeat
        const i = line.indexOf(":");
        const field = i < 0 ? line : line.slice(0, i);
        const value = i < 0 ? "" : line.slice(i + 1).replace(/^ /, "");
        if (field === "data") frame.data.push(value);
        else if (field === "id") frame.id = value;
        else if (field === "event") frame.event = value;
      }
      if (frame.data.length) frames.push({ ...frame, data: frame.data.join("\n") });
    }
    return frames;
  }
}
