import { createApp } from 'vue'
import { createPinia } from 'pinia'
import ElementPlus from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/dist/index.css'
// T1.3：Element Plus 暗色变量集。必须在 main.css 之前引入——main.css 的兜底桥接要压过它。
import 'element-plus/theme-chalk/dark/css-vars.css'
import './styles/main.css'
import App from './App.vue'
import router from './router'
import { getBrand } from './api'
import { useAuthStore } from './stores/auth'
import { useBrandStore } from './stores/brand'

const app = createApp(App)
app.use(createPinia())
app.use(router)
app.use(ElementPlus, { locale: zhCn })

// T1.3 注入器：顺序是「同步兜底 → 异步刷新 → mount」，顺序不能换。
// ① 同步：先用上次缓存的品牌包铺一遍 :root，避免首屏闪默认蓝。persist=false：缓存不重写。
const brand = useBrandStore()
if (brand.package) brand.apply(brand.package, false)

// ② 异步：只在租户通道且已登录时拉最新包；平台台（/platform/**）不调，
//    否则平台台会拿到上一个租户的 Logo（品牌缓存只在租户通道写，平台台登录后由 T1.4 调 brand.clear()）。
const auth = useAuthStore()
if (auth.loggedIn && !window.location.pathname.startsWith('/platform')) {
  getBrand()
    .then((pkg) => brand.apply(pkg))
    .catch(() => {
      // 品牌接口失败静默：不阻断应用、不弹错；沿用缓存或 main.css 的兜底变量。
    })
}

app.mount('#app')
