import { defineConfig } from 'vite'
import { svelte } from '@sveltejs/vite-plugin-svelte'

// The output goes outside the source tree; Gradle sets the path.
export default defineConfig({
  plugins: [svelte()],
  base: './',
  build: { outDir: process.env.LUMAFRAME_WEB_OUT || 'dist', emptyOutDir: true },
  server: { proxy: { '/api': process.env.LUMAFRAME_DEV_API || 'http://127.0.0.1:8095' } },
})
