import { mount } from '@vue/test-utils'
import { expect, it, vi } from 'vitest'
import LoginView from './LoginView.vue'

vi.mock('vue-router', () => ({
  useRoute: () => ({ query: {} }),
  useRouter: () => ({ replace: vi.fn() }),
}))

it('密码默认隐藏，切换显示和隐藏时保留输入且不提交表单', async () => {
  const wrapper = mount(LoginView, { attachTo: document.body })
  try {
    const form = wrapper.get('form')
    const submit = vi.fn()
    form.element.addEventListener('submit', submit)
    await wrapper.get('input[autocomplete="username"]').setValue('demo')
    const input = wrapper.get<HTMLInputElement>('input[autocomplete="current-password"]')
    await input.setValue('demo-only')
    expect(input.element.type).toBe('password')

    const toggle = wrapper.findAll('button').find(button => button.text() === '显示密码')
    expect(toggle, '登录页应提供“显示密码”按钮').toBeDefined()
    expect(toggle!.attributes('type')).toBe('button')
    await toggle!.trigger('click')
    expect(input.element.type).toBe('text')
    expect(input.element.value).toBe('demo-only')
    expect(toggle!.text()).toBe('隐藏密码')

    await toggle!.trigger('click')
    expect(input.element.type).toBe('password')
    expect(input.element.value).toBe('demo-only')
    expect(toggle!.text()).toBe('显示密码')
    expect(submit).not.toHaveBeenCalled()
  } finally {
    wrapper.unmount()
  }
})
