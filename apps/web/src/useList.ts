import { ref } from 'vue'
import {useLiveRefresh} from './live'
import { api, message } from './api'
import type { Page } from './types'
export function useList<T>() {
  const data = ref<Page<T>>({items:[],page:0,size:20,total:0})
  const loading = ref(false); const error = ref(''); let serial = 0
  let lastPath=''
  useLiveRefresh(()=>{
    if(lastPath&&!loading.value&&!document.querySelector('dialog[open]'))return load(lastPath,true)
  })
  async function load(path: string,silent=false) {
    lastPath=path
    const current = ++serial; if(!silent)loading.value=true
    try { const result = await api<Page<T>>(path); if (current === serial){data.value = result as typeof data.value;error.value=''} }
    catch(e) { if (current === serial) error.value = message(e) }
    finally { if (current === serial) loading.value = false }
  }
  return {data,loading,error,load}
}
