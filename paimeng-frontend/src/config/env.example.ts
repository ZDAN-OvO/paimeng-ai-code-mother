/**
 * 环境变量配置说明
 *
 * 在项目根目录创建 .env.local 或 .env.development 文件，并添加以下配置：
 *
 * # 应用部署域名
 * VITE_DEPLOY_DOMAIN=http://localhost
 *
 * # API 基础地址
 * VITE_API_BASE_URL=http://localhost:8123/api
 * # 开发也可使用 Vite 代理 VITE_API_BASE_URL=/api
 *
 * # 预览须使用独立主机
 * VITE_STATIC_BASE_URL=http://127.0.0.1:8123/api/static
 *
 * 生产环境可以创建 .env.production 文件：
 *
 * # 生产环境配置示例
 * VITE_DEPLOY_DOMAIN=https://your-domain.com
 * VITE_API_BASE_URL=https://api.your-domain.com/api
 * VITE_STATIC_BASE_URL=https://preview.your-domain.com/api/static
 */

export {}
