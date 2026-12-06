class OvertoneCaptureProcessor extends AudioWorkletProcessor {
  constructor() {
    super();
    this.left = new Float32Array(4096);
    this.right = new Float32Array(4096);
    this.offset = 0;
  }
  process(inputs, outputs) {
    const input = inputs[0];
    const output = outputs[0];
    if (output) for (const channel of output) channel.fill(0);
    if (!input || !input[0] || input[0].length === 0) return true;
    const left = input[0];
    const right = input.length > 1 ? input[1] : left;
    let offset = 0;
    while (offset < left.length) {
      const count = Math.min(4096 - this.offset, left.length - offset);
      this.left.set(left.subarray(offset, offset + count), this.offset);
      this.right.set(right.subarray(offset, offset + count), this.offset);
      this.offset += count;
      offset += count;
      if (this.offset === 4096) {
        this.port.postMessage({ left: this.left.buffer, right: this.right.buffer }, [this.left.buffer, this.right.buffer]);
        this.left = new Float32Array(4096);
        this.right = new Float32Array(4096);
        this.offset = 0;
      }
    }
    return true;
  }
}
registerProcessor("overtone-capture", OvertoneCaptureProcessor);
