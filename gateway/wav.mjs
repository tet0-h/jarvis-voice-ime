export function validWav(w) {
  if (w.length < 46 || w.length > 44 + 48000 * 8 * 2 || w.length % 2) return false;
  if (w.toString('ascii', 0, 4) !== 'RIFF' || w.toString('ascii', 8, 16) !== 'WAVEfmt ' ||
      w.toString('ascii', 36, 40) !== 'data') return false;
  const rate = w.readUInt32LE(24);
  return [16000, 44100, 48000].includes(rate) && w.length <= 44 + rate * 8 * 2 &&
    w.readUInt32LE(4) === w.length - 8 && w.readUInt32LE(16) === 16 &&
    w.readUInt16LE(20) === 1 && w.readUInt16LE(22) === 1 &&
    w.readUInt32LE(28) === rate * 2 && w.readUInt16LE(32) === 2 && w.readUInt16LE(34) === 16 &&
    w.readUInt32LE(40) === w.length - 44;
}
