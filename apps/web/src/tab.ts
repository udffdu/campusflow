// This random selector is not a session credential. The gateway retains HttpOnly on the real cookie.
const storageKey='cf.tab'
const saved=sessionStorage.getItem(storageKey)
const navigation=performance.getEntriesByType?.('navigation')[0] as PerformanceNavigationTiming|undefined
// A duplicated or opener-created tab can inherit sessionStorage. Only a reload resumes a session.
export const tabId=saved && /^[a-f0-9]{32}$/.test(saved) && navigation?.type==='reload'
  ? saved : Array.from(crypto.getRandomValues(new Uint8Array(16)),v=>v.toString(16).padStart(2,'0')).join('')
sessionStorage.setItem(storageKey,tabId)

export function tabFetch(path:string,options:RequestInit={}){
  if(!path.startsWith('/api/')) throw new Error('仅允许同源 API 路径')
  return fetch(path,{...options,headers:{...options.headers,'X-CF-Tab':tabId}})
}
