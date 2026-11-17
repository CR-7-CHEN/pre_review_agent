import { defineConfig } from 'vite';
export default defineConfig({
  server: {
    port: 5176,
    strictPort: true,
    proxy: { '/api': { target: 'http://127.0.0.1:8080', headers: { 'x-forwarded-proto': 'https' } } },
  },
  build: { sourcemap: false, chunkSizeWarningLimit: 700 },
});
