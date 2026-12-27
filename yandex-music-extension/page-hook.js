/**
 * Main-world bridge для SPA-навигации music.yandex.ru: перехватывает
 * `history.pushState`/`replaceState` и `popstate`/`hashchange` страницы и шлёт
 * DOM-событие content-script'у (изолированный мир не видит вызовы истории страницы).
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */
;(function () {
  if (window.__karaokeYmPageHook) return
  window.__karaokeYmPageHook = true

  function notify() {
    try {
      window.dispatchEvent(new CustomEvent('karaoke-ym:navigation'))
    } catch (e) {
      // не ломаем страницу
    }
  }

  function wrapHistory(name) {
    const original = history[name]
    if (typeof original !== 'function') return
    history[name] = function (...args) {
      const result = original.apply(this, args)
      notify()
      return result
    }
  }

  wrapHistory('pushState')
  wrapHistory('replaceState')
  window.addEventListener('popstate', notify)
  window.addEventListener('hashchange', notify)
})()
