// 한국 시간(Asia/Seoul) 기준 오늘 날짜 "YYYY-MM-DD". 잔액 기준일 입력의 최대값과 사전 검사에만 쓴다(서버가 최종 판정).
const KST_PARTS = new Intl.DateTimeFormat('en-CA', { timeZone: 'Asia/Seoul', year: 'numeric', month: '2-digit', day: '2-digit' })

export function kstToday(now: Date = new Date()): string {
  const parts = KST_PARTS.formatToParts(now)
  const get = (type: string) => parts.find((p) => p.type === type)?.value ?? ''
  return `${get('year')}-${get('month')}-${get('day')}`
}

/** 실제로 있는 날짜인지("2026-02-30"은 아님). */
export function isRealDate(value: string): boolean {
  if (!/^\d{4}-\d{2}-\d{2}$/.test(value)) return false
  const [y = 0, m = 0, d = 0] = value.split('-').map(Number)
  const t = new Date(Date.UTC(y, m - 1, d))
  return t.getUTCFullYear() === y && t.getUTCMonth() === m - 1 && t.getUTCDate() === d
}
