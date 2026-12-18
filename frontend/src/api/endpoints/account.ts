import { getShared } from '../http'
import type { MeResponse } from '../types'

export interface MeResult {
  me: MeResponse
  /** ETag(profileVersion). 내 정보 수정(P7-9)에서 If-Match로 쓴다. */
  etag: string | null
}

export async function fetchMe(): Promise<MeResult> {
  const res = await getShared<MeResponse>('/me')
  return { me: res.data, etag: res.headers['etag'] ?? null }
}
