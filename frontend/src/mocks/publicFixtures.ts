// 개발 전용 공개 화면 Mock 데이터(FINSCOPE_DEV_MOCK). 운영 빌드에 포함되지 않는다. 실제 공지가 아니다.
import type { MaintenanceView, NoticeView } from '@/api/types'

function notice(id: number, title: string, body: string, publishedAt: string, pinned = false): NoticeView {
  return { id, title, body, pinned, publishedAt, publishStartsAt: null, publishEndsAt: null, updatedAt: publishedAt }
}

export const MOCK_PINNED: NoticeView[] = [
  notice(
    101,
    'CSV 업로드 형식 안내',
    '거래 내역을 CSV 파일로 등록할 수 있습니다.\n업로드하기 전에 지원하는 CSV 형식과 필수 항목을 확인해 주세요.\n파일 크기는 최대 10MB까지 지원합니다.',
    '2026-12-15T10:00:00+09:00',
    true,
  ),
]

/** 고정이 아닌 공지 25건(한 페이지 20건 → "더 보기" 확인용). 최신순. */
export const MOCK_ITEMS: NoticeView[] = Array.from({ length: 25 }, (_, k) => {
  const id = 100 - k
  const day = String(28 - k).padStart(2, '0')
  const month = k < 18 ? '11' : '10'
  const title = k === 0 ? '개발용 공지: 아주 긴 제목이 화면 폭을 넘을 때 줄바꿈과 정렬이 어떻게 보이는지 확인하기 위한 공지사항 제목입니다' : `개발용 공지 ${25 - k}`
  return notice(id, title, `개발 서버 확인용 공지 본문입니다.\n<b>태그처럼 보이는 글자</b>도 글자 그대로 보여야 합니다.`, `2026-${month}-${day}T09:00:00+09:00`)
})

export const MOCK_MAINTENANCE: MaintenanceView = {
  current: [{ id: 7, title: '정기 시스템 점검 안내', body: '데이터베이스 정기 점검을 진행합니다.\n점검 중에는 거래 등록과 분석 조회가 일시 중단됩니다.', scheduledStartAt: '2026-12-18T02:00:00+09:00', scheduledEndAt: '2026-12-18T23:30:00+09:00' }],
  upcoming: [{ id: 8, title: '서버 이전 작업 예정', body: '서버 이전 작업이 예정되어 있습니다.', scheduledStartAt: '2026-12-24T01:00:00+09:00', scheduledEndAt: '2026-12-24T03:00:00+09:00' }],
}
