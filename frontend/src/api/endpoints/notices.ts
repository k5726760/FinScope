// 공개 공지·점검 안내 조회(API §9.4). 인증이 필요 없는 공개 API다.
import { getShared, request } from '../http'
import type { MaintenanceView, NoticePage, NoticeView } from '../types'

/** 서버 기본값(50)보다 작게 받아 "더 보기"로 이어 받는다(서버 허용 1~100). */
export const NOTICE_PAGE_SIZE = 20

export async function fetchNoticePage(cursor: string | null, limit: number = NOTICE_PAGE_SIZE, signal?: AbortSignal): Promise<NoticePage> {
  const params = cursor ? { limit, cursor } : { limit }
  return (await request<NoticePage>('GET', '/notices', { params, signal })).data
}

export async function fetchNotice(id: number, signal?: AbortSignal): Promise<NoticeView> {
  return (await request<NoticeView>('GET', `/notices/${id}`, { signal })).data
}

export async function fetchMaintenance(): Promise<MaintenanceView> {
  return (await getShared<MaintenanceView>('/maintenance')).data
}
