// 프로필 사진 사전 검사와 미리보기. 서버(ProfileImageProcessor)와 같은 기준·순서로 보고, 최종 판단은 서버가 한다.
// 서버는 사진의 회전 정보(EXIF)를 쓰지 않는데 브라우저는 자동으로 돌려 보여 준다. 미리보기가 저장 결과와 같도록 회전 정보를 뺀 사본을 그린다.
// (서버로는 고른 파일을 그대로 보낸다. 파일 이름·내용을 로그에 남기지 않는다.)

export const PHOTO_MAX_BYTES = 2 * 1024 * 1024
export const PHOTO_MIN_PIXELS = 64
export const PHOTO_MAX_PIXELS = 4096
export const PHOTO_OUTPUT_PIXELS = 256

export type PhotoProblem = 'empty' | 'format' | 'size' | 'dimensions' | 'unreadable'
export type PhotoCheck = { ok: true; upright: Blob } | { ok: false; problem: PhotoProblem }

const PNG_SIGNATURE = [0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a]

export function detectFormat(b: Uint8Array): 'jpeg' | 'png' | null {
  if (b.length >= 3 && b[0] === 0xff && b[1] === 0xd8 && b[2] === 0xff) return 'jpeg'
  if (b.length >= 8 && PNG_SIGNATURE.every((v, i) => b[i] === v)) return 'png'
  return null
}

interface Parsed {
  width: number
  height: number
  /** 빼야 하는 회전 정보 구간 [시작, 끝) */
  drop: [number, number][]
}

const u16 = (b: Uint8Array, i: number) => (b[i]! << 8) | b[i + 1]!
const u32 = (b: Uint8Array, i: number) => u16(b, i) * 65536 + u16(b, i + 2)
const ascii = (b: Uint8Array, i: number, n: number) => String.fromCharCode(...b.subarray(i, i + n))

function parseJpeg(b: Uint8Array): Parsed | null {
  const drop: [number, number][] = []
  let size: { width: number; height: number } | null = null
  let i = 2
  while (i + 4 <= b.length) {
    if (b[i] !== 0xff) return null
    const marker = b[i + 1]!
    if (marker === 0xff) {
      i += 1 // 채움 바이트
      continue
    }
    if (marker === 0x01 || (marker >= 0xd0 && marker <= 0xd8)) {
      i += 2 // 길이가 없는 표시
      continue
    }
    if (marker === 0xd9) break
    const length = u16(b, i + 2)
    const end = i + 2 + length
    if (length < 2 || end > b.length) return null
    // SOF0~SOF15(DHT·JPG·DAC 제외)에 크기가 있다.
    if (marker >= 0xc0 && marker <= 0xcf && marker !== 0xc4 && marker !== 0xc8 && marker !== 0xcc) {
      if (length < 7) return null
      size ??= { height: u16(b, i + 5), width: u16(b, i + 7) }
    }
    if (marker === 0xe1 && ascii(b, i + 4, 4) === 'Exif') drop.push([i, end])
    if (marker === 0xda) break // 여기부터 압축된 그림
    i = end
  }
  return size ? { ...size, drop } : null
}

function parsePng(b: Uint8Array): Parsed | null {
  if (b.length < 33 || ascii(b, 12, 4) !== 'IHDR') return null
  const drop: [number, number][] = []
  let i = 8
  while (i + 12 <= b.length) {
    const end = i + 12 + u32(b, i)
    if (end > b.length) break
    const type = ascii(b, i + 4, 4)
    if (type === 'eXIf') drop.push([i, end])
    if (type === 'IEND') break
    i = end
  }
  return { width: u32(b, 16), height: u32(b, 20), drop }
}

function without(b: Uint8Array<ArrayBuffer>, drop: [number, number][]): Uint8Array<ArrayBuffer>[] {
  const parts: Uint8Array<ArrayBuffer>[] = []
  let from = 0
  for (const [start, end] of drop) {
    parts.push(b.subarray(from, start))
    from = end
  }
  parts.push(b.subarray(from))
  return parts
}

export async function checkPhoto(file: Blob): Promise<PhotoCheck> {
  if (file.size === 0) return { ok: false, problem: 'empty' }
  if (file.size > PHOTO_MAX_BYTES) return { ok: false, problem: 'size' }
  let bytes: Uint8Array<ArrayBuffer>
  try {
    bytes = new Uint8Array(await file.arrayBuffer())
  } catch {
    return { ok: false, problem: 'unreadable' }
  }
  const format = detectFormat(bytes)
  if (!format) return { ok: false, problem: 'format' }
  const parsed = format === 'jpeg' ? parseJpeg(bytes) : parsePng(bytes)
  if (!parsed) return { ok: false, problem: 'unreadable' }
  const inRange = (n: number) => n >= PHOTO_MIN_PIXELS && n <= PHOTO_MAX_PIXELS
  if (!inRange(parsed.width) || !inRange(parsed.height)) return { ok: false, problem: 'dimensions' }
  return { ok: true, upright: new Blob(without(bytes, parsed.drop), { type: `image/${format}` }) }
}

/** 저장될 모습 그대로 그린다: 가운데 정사각형, 256×256, 투명한 곳은 흰색. 읽을 수 없는 그림이면 예외. */
export async function drawStoredPreview(upright: Blob, canvas: HTMLCanvasElement): Promise<void> {
  const bitmap = await createImageBitmap(upright)
  try {
    const side = Math.min(bitmap.width, bitmap.height)
    canvas.width = PHOTO_OUTPUT_PIXELS
    canvas.height = PHOTO_OUTPUT_PIXELS
    const g = canvas.getContext('2d')
    if (!g) throw new Error('canvas unavailable')
    g.fillStyle = '#fff'
    g.fillRect(0, 0, canvas.width, canvas.height)
    g.imageSmoothingQuality = 'high'
    const x = Math.floor((bitmap.width - side) / 2)
    const y = Math.floor((bitmap.height - side) / 2)
    g.drawImage(bitmap, x, y, side, side, 0, 0, canvas.width, canvas.height)
  } finally {
    bitmap.close()
  }
}
