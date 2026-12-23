// 표준 카테고리 (API §4.5, 인증 불필요). 목록·순서·표시명은 서버 응답 그대로 쓰고 화면에 따로 두지 않는다.
import { ApiContractError, isNullableString, isRecord } from '../contract'
import { getShared } from '../http'
import type { CategoryItem } from '../types'

export const CATEGORIES_PATH = '/categories'

export function parseCategories(data: unknown): CategoryItem[] {
  if (!isRecord(data) || !Array.isArray(data.items)) throw new ApiContractError('categories')
  const seen = new Set<string>()
  return data.items.map((raw) => {
    if (!isRecord(raw) || typeof raw.code !== 'string' || raw.code === '' || !isNullableString(raw.displayName) || seen.has(raw.code)) {
      throw new ApiContractError('categories')
    }
    seen.add(raw.code)
    return { code: raw.code, displayName: raw.displayName }
  })
}

export async function fetchCategories(): Promise<CategoryItem[]> {
  const res = await getShared<unknown>(CATEGORIES_PATH)
  return parseCategories(res.data)
}
