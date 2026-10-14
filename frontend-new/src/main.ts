import { createApp } from 'vue'
import { migrateLegacyTokens } from '@/utils/tokenStorage'
import { createPinia } from 'pinia'
import App from './App.vue'
import router from './router'
import i18n, { applyLocale } from './i18n'
import './assets/styles/main.css'
import './assets/styles/transitions.css'

// 启动即应用已保存语言（vue-i18n / html lang / dayjs）
applyLocale(localStorage.getItem('tf_locale'))

// ISSUE-047：旧版本把令牌写进了 localStorage。升级后必须先把它们搬到
// sessionStorage / 内存并删干净，否则"不再存 localStorage"等于没修 ——
// 老用户登录过一次，两张票就永远留在那儿。
migrateLegacyTokens()

const app = createApp(App)

app.use(createPinia())
app.use(router)
app.use(i18n)

app.mount('#app')
