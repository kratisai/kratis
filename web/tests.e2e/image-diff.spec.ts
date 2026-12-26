import { expect, test } from '@playwright/test'
import { mkdirSync } from 'node:fs'
import path from 'node:path'

const FORMATS = ['png', 'jpeg', 'webp', 'svg', 'gif', 'avif', 'ico', 'apng', 'bmp'] as const
const REQUIRED_STATUS_FORMATS = ['png', 'jpeg', 'svg', 'webp', 'gif'] as const
const SCREENSHOT_DIR = path.resolve(process.cwd(), '../.kratis/screenshots/image-diff')

async function openFixture(page: import('@playwright/test').Page, query: Record<string, string>) {
  const search = new URLSearchParams(query).toString()
  await page.goto(`/tests.e2e/image-diff.html?${search}`)
  await expect(page.getByTestId('diff-image-viewer').first()).toBeVisible()
}

async function waitForImage(page: import('@playwright/test').Page, testId: string) {
  const locator = page.getByTestId(testId).first()
  await expect(locator).toBeVisible()
  await expect
    .poll(async () =>
      locator.evaluate((image) => {
        const element = image as HTMLImageElement
        return element.complete && element.naturalWidth > 0 && element.naturalHeight > 0
      }),
    )
    .toBe(true)
}

test('renders all supported browser image formats', async ({ page }) => {
  for (const format of FORMATS) {
    await openFixture(page, { format, status: 'MODIFIED' })
    await waitForImage(page, 'image-old')
    await waitForImage(page, 'image-new')
    await expect(page.getByTestId('image-status-badge')).toHaveText('Modified')
    await expect(page.getByTestId('image-mode-swipe')).toBeEnabled()
  }
})

test('renders added, deleted, and modified image cards for required formats', async ({ page }) => {
  for (const format of REQUIRED_STATUS_FORMATS) {
    await openFixture(page, { format, status: 'ADDED' })
    await waitForImage(page, 'image-new')
    await expect(page.getByTestId('image-old')).toHaveCount(0)
    await expect(page.getByTestId('image-status-badge')).toHaveText('Added')
    await expect(page.getByTestId('image-mode-swipe')).toBeDisabled()
    await expect(page.getByTestId('image-mode-onion')).toBeDisabled()
    await expect(page.getByTestId('image-mode-difference')).toBeDisabled()

    await openFixture(page, { format, status: 'DELETED' })
    await waitForImage(page, 'image-old')
    await expect(page.getByTestId('image-new')).toHaveCount(0)
    await expect(page.getByTestId('image-status-badge')).toHaveText('Deleted')

    await openFixture(page, { format, status: 'MODIFIED' })
    await waitForImage(page, 'image-old')
    await waitForImage(page, 'image-new')
    await expect(page.getByTestId('image-status-badge')).toHaveText('Modified')
    await expect(page.getByTestId('image-mode-swipe')).toBeEnabled()
  }
})

test.describe('required visual screenshots', () => {
  test.beforeAll(() => {
    mkdirSync(SCREENSHOT_DIR, { recursive: true })
  })

  test('captures side-by-side comparison with dimensions and sizes', async ({ page }, testInfo) => {
    test.skip(testInfo.project.name !== 'desktop', 'desktop screenshot only')
    await openFixture(page, { format: 'png', status: 'MODIFIED' })
    await waitForImage(page, 'image-old')
    await waitForImage(page, 'image-new')
    await expect(page.getByTestId('image-dimensions-badge')).toHaveText(
      '800 × 600 px → 1024 × 768 px',
    )
    await expect(page.getByTestId('image-size-badge')).toContainText('KB')
    await page.screenshot({
      path: path.join(SCREENSHOT_DIR, '01-diff-image-side-by-side.png'),
    })
  })

  test('captures swipe slider at 50 percent', async ({ page }, testInfo) => {
    test.skip(testInfo.project.name !== 'desktop', 'desktop screenshot only')
    await openFixture(page, { format: 'png', status: 'MODIFIED' })
    await waitForImage(page, 'image-old')
    await waitForImage(page, 'image-new')
    await page.getByRole('tab', { name: 'Swipe' }).click()
    await expect(page.getByTestId('image-overlay-swipe')).toBeVisible()
    await expect(page.getByRole('slider', { name: 'Swipe position' })).toHaveAttribute(
      'aria-valuenow',
      '50',
    )
    const clipPath = await page
      .getByTestId('image-new')
      .evaluate((element) => getComputedStyle(element).clipPath)
    expect(clipPath).toBe('inset(0px 0px 0px 50%)')
    await page.screenshot({
      path: path.join(SCREENSHOT_DIR, '02-diff-image-swipe-slider.png'),
    })
  })

  test('captures onion skin overlay at 50 percent opacity', async ({ page }, testInfo) => {
    test.skip(testInfo.project.name !== 'desktop', 'desktop screenshot only')
    await openFixture(page, { format: 'jpeg', status: 'MODIFIED' })
    await waitForImage(page, 'image-old')
    await waitForImage(page, 'image-new')
    await page.getByRole('tab', { name: 'Onion Skin' }).click()
    await expect(page.getByTestId('image-overlay-onion')).toBeVisible()
    await expect(page.getByTestId('image-onion-opacity')).toHaveText('50%')
    await expect(page.getByTestId('image-new')).toHaveCSS('opacity', '0.5')
    await page.screenshot({
      path: path.join(SCREENSHOT_DIR, '03-diff-image-onion-skin.png'),
    })
  })

  test('captures difference blend mode', async ({ page }, testInfo) => {
    test.skip(testInfo.project.name !== 'desktop', 'desktop screenshot only')
    await openFixture(page, { format: 'webp', status: 'MODIFIED' })
    await waitForImage(page, 'image-old')
    await waitForImage(page, 'image-new')
    await page.getByRole('tab', { name: 'Difference' }).click()
    await expect(page.getByTestId('image-overlay-difference')).toBeVisible()
    await expect(page.getByTestId('image-new')).toHaveCSS('mix-blend-mode', 'difference')
    await page.screenshot({
      path: path.join(SCREENSHOT_DIR, '04-diff-image-difference-mode.png'),
    })
  })

  test('captures 2.5x synchronized zoom and pan with checkerboard', async ({ page }, testInfo) => {
    test.skip(testInfo.project.name !== 'desktop', 'desktop screenshot only')
    await openFixture(page, { format: 'png', status: 'MODIFIED' })
    await waitForImage(page, 'image-old')
    await waitForImage(page, 'image-new')

    for (let step = 0; step < 3; step += 1) {
      await page.getByRole('button', { name: 'Zoom in' }).click()
    }
    await expect(page.getByTestId('image-zoom-badge')).toHaveText('250%')

    const oldViewport = page.getByTestId('image-viewport-old')
    const newViewport = page.getByTestId('image-viewport-new')
    const box = await oldViewport.boundingBox()
    if (!box) throw new Error('Missing old image viewport')
    await page.mouse.move(box.x + box.width / 2, box.y + box.height / 2)
    await page.mouse.down()
    await page.mouse.move(box.x + box.width / 2 + 120, box.y + box.height / 2 + 50, {
      steps: 8,
    })
    await page.mouse.up()

    const oldTransform = await page
      .getByTestId('image-old')
      .evaluate((image) => (image as HTMLElement).style.transform)
    const newTransform = await page
      .getByTestId('image-new')
      .evaluate((image) => (image as HTMLElement).style.transform)
    expect(oldTransform).toBe(newTransform)
    expect(oldTransform).toContain('scale(2.5)')
    expect(oldTransform).not.toContain('translate3d(0px, 0px, 0)')
    await expect(oldViewport).toHaveCSS('background-image', /linear-gradient/)
    await expect(newViewport).toHaveCSS('background-image', /linear-gradient/)
    await page.screenshot({
      path: path.join(SCREENSHOT_DIR, '05-diff-image-zoomed-pan.png'),
    })
  })

  test('captures SVG visual diff and source diff', async ({ page }, testInfo) => {
    test.skip(testInfo.project.name !== 'desktop', 'desktop screenshot only')
    await openFixture(page, { format: 'svg', status: 'MODIFIED', variant: 'svg-compare' })
    const cards = page.getByTestId('diff-image-viewer')
    await expect(cards).toHaveCount(2)
    await waitForImage(page, 'image-old')
    const sourcePanel = page.getByTestId('svg-source-panel')
    await sourcePanel.getByTestId('svg-view-source').click()
    await expect(sourcePanel.getByTestId('diff-hunk-viewer')).toBeVisible()
    await expect(sourcePanel.getByTestId('diff-hunk-viewer')).toContainText(/dcfce7|Kratis/)
    await page.screenshot({
      path: path.join(SCREENSHOT_DIR, '06-diff-svg-visual-vs-code.png'),
    })
  })
})
