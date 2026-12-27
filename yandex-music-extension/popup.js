/**
 * Popup расширения: статус авторизации, вход/переавторизация, отчёт последнего пакета.
 *
 * @see knowledge/product/features/yandex-music-downloader.md
 */

const authEl = document.getElementById('auth-status')
const loginBtn = document.getElementById('login-btn')
const instructionEl = document.getElementById('instruction')
const reportEl = document.getElementById('report')

let currentStatus = 'none'

function renderReport(report) {
  if (!report) {
    reportEl.textContent = 'Отчётов пока нет.'
    return
  }
  const lines = [
    `Режим: ${report.mode || 'batch'}`,
    `Всего треков: ${report.total}`,
    `Скачано: ${report.downloaded}, пропущено: ${report.skipped}, ошибок: ${report.failed}`,
  ]
  if (report.stoppedByAuth) lines.push('Пакет остановлен: требуется переавторизация (401).')
  for (const warning of report.warnings || []) {
    const album = warning.album ? ` (${warning.album})` : ''
    lines.push(`! [предупреждение]${album}: ${warning.reason || ''}`)
  }
  for (const item of report.items || []) {
    const name = item.title || item.trackId || '—'
    const reason = item.reason ? ` — ${item.reason}` : ''
    lines.push(`• [${item.status}] ${name}${reason}`)
  }
  reportEl.textContent = lines.join('\n')
}

function renderStatus(authStatus) {
  currentStatus = authStatus
  if (authStatus === 'ok') {
    authEl.textContent = 'Авторизовано'
    loginBtn.textContent = 'Переавторизоваться'
    instructionEl.textContent = ''
  } else if (authStatus === 'reauth') {
    authEl.textContent = 'Требуется переавторизация (токен недействителен, 401)'
    loginBtn.textContent = 'Войти заново'
    instructionEl.textContent =
      'Нажмите кнопку входа и подтвердите доступ. Токен хранится локально в браузере.'
  } else {
    authEl.textContent = 'Не авторизовано'
    loginBtn.textContent = 'Войти через Яндекс'
    instructionEl.textContent =
      'Однократный вход через OAuth Яндекс.Музыки. Токен хранится в chrome.storage.local.'
  }
}

async function refresh() {
  try {
    const response = await chrome.runtime.sendMessage({ type: 'ym:getStatus' })
    if (response && response.ok) {
      renderStatus(response.tokenStatus === 'ok' && response.hasToken ? 'ok' : response.tokenStatus)
      renderReport(response.report)
    } else {
      authEl.textContent = 'Ошибка получения статуса'
    }
  } catch (e) {
    authEl.textContent = 'Ошибка связи с расширением'
  }
}

loginBtn.addEventListener('click', async () => {
  try {
    await chrome.runtime.sendMessage({ type: 'ym:startOAuth' })
    instructionEl.textContent = 'Открыта вкладка входа через Яндекс. Подтвердите доступ.'
  } catch (e) {
    instructionEl.textContent = 'Не удалось открыть окно авторизации'
  }
})

refresh()
setInterval(refresh, 2000)
