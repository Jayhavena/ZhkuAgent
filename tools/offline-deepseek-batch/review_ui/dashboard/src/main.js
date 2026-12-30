import { createApp } from 'vue'
import './style.css'

const app = document.getElementById('app')
const view = app.dataset.desk ? import('./ReviewDesk.vue') : import('./App.vue')
view.then(({default: component}) => createApp(component).mount(app))
