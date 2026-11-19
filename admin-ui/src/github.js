export function randomSecret(fill) {
  const bytes = fill(new Uint8Array(32));
  return Array.from(bytes, (b) => b.toString(16).padStart(2, '0')).join('');
}
