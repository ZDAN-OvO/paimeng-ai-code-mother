import { fileURLToPath, URL } from 'node:url'

import { defineConfig, type Connect, type Plugin } from 'vite'
import vue from '@vitejs/plugin-vue'
import vueDevTools from 'vite-plugin-vue-devtools'

function isolatePreviewRoutes(): Plugin {
  const rejectStatic: Connect.NextHandleFunction = (request, response, next) => {
    const path = new URL(request.url || '/', 'http://localhost').pathname
    if (path === '/api/static' || path.startsWith('/api/static/')) {
      response.statusCode = 404
      response.end()
      return
    }
    next()
  }
  return {
    name: 'isolate-preview-routes',
    configureServer(server) {
      server.middlewares.use(rejectStatic)
    },
    configurePreviewServer(server) {
      server.middlewares.use(rejectStatic)
    },
  }
}

export default defineConfig({
  plugins: [isolatePreviewRoutes(), vue(), vueDevTools()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    host: 'localhost',
    proxy: {
      '/api': {
        target: 'http://localhost:8123',
        changeOrigin: true,
        secure: false,
      },
    },
  },
})
