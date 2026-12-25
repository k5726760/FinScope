// 사진 사전 검사: 서버와 같은 기준·순서, 회전 정보 제거. 바이트는 직접 만든 합성 값이다.
import { describe, expect, it } from 'vitest'
import { PHOTO_MAX_BYTES, checkPhoto, detectFormat, type PhotoCheck } from '../photoFile'

const seg = (marker: number, body: number[]) => [0xff, marker, ((body.length + 2) >> 8) & 255, (body.length + 2) & 255, ...body]
const sof = (w: number, h: number, marker = 0xc0) => seg(marker, [8, h >> 8, h & 255, w >> 8, w & 255, 1, 1, 0x11, 0])
const EXIF = seg(0xe1, [0x45, 0x78, 0x69, 0x66, 0, 0, 1, 2, 3])
const XMP = seg(0xe1, [0x68, 0x74, 0x74, 0x70, 0])
const SOS = [...seg(0xda, [1, 1, 0, 0, 63, 0]), 0x12, 0x34, 0xff, 0xd9]
const jpeg = (...parts: number[][]) => new Uint8Array([0xff, 0xd8, ...parts.flat()])
const be32 = (n: number) => [(n >>> 24) & 255, (n >>> 16) & 255, (n >>> 8) & 255, n & 255]
const chunk = (type: string, body: number[]) => [...be32(body.length), ...[...type].map((c) => c.charCodeAt(0)), ...body, 0, 0, 0, 0]
const png = (w: number, h: number, ...extra: number[][]) =>
  new Uint8Array([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, ...chunk('IHDR', [...be32(w), ...be32(h), 8, 6, 0, 0, 0]), ...extra.flat(), ...chunk('IEND', [])])
const check = (b: Uint8Array<ArrayBuffer>) => checkPhoto(new Blob([b]))
const problem = (r: PhotoCheck) => (r.ok ? null : r.problem)
async function bytes(r: PhotoCheck): Promise<number[]> {
  if (!r.ok) throw new Error(r.problem)
  return [...new Uint8Array(await r.upright.arrayBuffer())]
}

describe('형식·용량·크기', () => {
  it('확장자가 아니라 내용으로 형식을 본다', () => {
    expect(detectFormat(jpeg(sof(64, 64)))).toBe('jpeg')
    expect(detectFormat(png(64, 64))).toBe('png')
    expect(detectFormat(new Uint8Array([0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 0, 0]))).toBeNull()
  })

  it('빈 파일, 다른 형식, 2MB 초과를 각각 구분하고 용량을 형식보다 먼저 본다', async () => {
    expect(problem(await check(new Uint8Array()))).toBe('empty')
    expect(problem(await check(new Uint8Array([1, 2, 3, 4])))).toBe('format')
    expect(problem(await check(new Uint8Array(PHOTO_MAX_BYTES + 1)))).toBe('size')
    expect(problem(await check(new Uint8Array(PHOTO_MAX_BYTES)))).toBe('format')
  })

  it.each([
    [63, 64, 'dimensions'],
    [64, 63, 'dimensions'],
    [64, 64, null],
    [4096, 4096, null],
    [4097, 64, 'dimensions'],
    [64, 4097, 'dimensions'],
  ] as const)('%i×%i → %s', async (w, h, expected) => {
    expect(problem(await check(jpeg(sof(w, h), SOS)))).toBe(expected)
    expect(problem(await check(png(w, h)))).toBe(expected)
  })

  it('프로그레시브(SOF2)도 읽고, 크기가 없거나 잘린 파일은 읽을 수 없다고 한다', async () => {
    expect(problem(await check(jpeg(sof(100, 80, 0xc2), SOS)))).toBeNull()
    expect(problem(await check(jpeg(SOS)))).toBe('unreadable')
    expect(problem(await check(jpeg(sof(100, 80).slice(0, 6))))).toBe('unreadable')
    expect(problem(await check(png(100, 100).slice(0, 20)))).toBe('unreadable')
  })
})

describe('회전 정보 제거', () => {
  it('JPEG는 Exif 구간만 빼고 나머지(XMP·그림)는 그대로 둔다', async () => {
    expect(await bytes(await check(jpeg(EXIF, XMP, sof(100, 80), SOS)))).toEqual([...jpeg(XMP, sof(100, 80), SOS)])
    expect(await bytes(await check(jpeg(sof(100, 80), EXIF, SOS)))).toEqual([...jpeg(sof(100, 80), SOS)])
  })

  it('PNG는 eXIf 청크만 뺀다', async () => {
    expect(await bytes(await check(png(100, 80, chunk('tEXt', [1]), chunk('eXIf', [1, 2, 3]))))).toEqual([...png(100, 80, chunk('tEXt', [1]))])
  })
})
