import { describe, expect, it } from 'vitest'

import { getImageMimeType, isImageFilePath } from '@/lib/diff-image'

describe('diff-image helpers', () => {
  it.each([
    ['a.png', 'image/png'],
    ['a.PNG', 'image/png'],
    ['a.apng', 'image/apng'],
    ['a.jpg', 'image/jpeg'],
    ['a.jpeg', 'image/jpeg'],
    ['a.jpe', 'image/jpeg'],
    ['a.webp', 'image/webp'],
    ['a.svg', 'image/svg+xml'],
    ['a.gif', 'image/gif'],
    ['a.avif', 'image/avif'],
    ['a.ico', 'image/x-icon'],
    ['a.cur', 'image/x-icon'],
    ['a.bmp', 'image/bmp'],
    ['dir/sub/logo.JPEG', 'image/jpeg'],
  ])('maps %s to %s', (path, mime) => {
    expect(isImageFilePath(path)).toBe(true)
    expect(getImageMimeType(path)).toBe(mime)
  })

  it.each(['file.txt', 'src/image.ts', 'noextension', 'dir.png/file', 'photo.tiff', 'photo.heic'])(
    'rejects non-image path %s',
    (path) => {
      expect(isImageFilePath(path)).toBe(false)
      expect(getImageMimeType(path)).toBeUndefined()
    },
  )
})
