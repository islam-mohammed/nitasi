import tailwindcss from '@tailwindcss/vite';
import react from '@vitejs/plugin-react';
import { fileURLToPath } from 'node:url';
import { defineConfig } from 'vitest/config';

// Where the development server finds the core (application-local.yaml). The dev container may name
// it otherwise.
const core = process.env.NITASI_CORE_URL ?? 'http://localhost:8090';

export default defineConfig({
  plugins: [react(), tailwindcss()],
  // @/ is src/, as shadcn's components.json expects.
  resolve: { alias: { '@': fileURLToPath(new URL('./src', import.meta.url)) } },
  // On a developer machine this server stands where the cell's gateway stands (P1-29): every
  // tenant's address, such as http://demo-clinic-a.nitasi.localhost:8080, serves the web app, and
  // its /api paths go on to the core. The page and the core then share one origin, as the session
  // cookie and the core's check of where a request comes from need, and the way back from each
  // tenant's sign-in pages (registered at port 8080) reaches the core. The host goes on unchanged,
  // because it names the tenant (docs/local-development.md, "The web app").
  server: {
    port: 8080,
    strictPort: true,
    proxy: { '/api': { target: core, changeOrigin: false } },
  },
  test: {
    environment: 'jsdom',
    globals: true,
    setupFiles: ['./src/setupTests.ts'],
  },
});
