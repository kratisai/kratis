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

test('keeps swipe divider and handle aligned, viewport-bounded, unscaled, and synced to clipPath when zoomed and panned', async ({
  page,
}, testInfo) => {
  test.skip(testInfo.project.name !== 'desktop', 'desktop geometry check')
  await openFixture(page, { format: 'png', status: 'MODIFIED' })
  await waitForImage(page, 'image-old')
  await waitForImage(page, 'image-new')
  await page.getByRole('tab', { name: 'Swipe' }).click()

  const viewport = page.getByTestId('image-overlay-swipe')
  const stage = page.getByTestId('image-overlay-stage')
  const divider = page.getByTestId('image-swipe-divider')
  const handle = page.getByTestId('image-swipe-handle')
  const newImage = page.getByTestId('image-new')
  await expect(viewport).toBeVisible()
  await expect(divider).toBeVisible()
  await expect(handle).toBeVisible()

  const readClipPercent = async () => {
    const clipPath = await newImage.evaluate((el) => getComputedStyle(el).clipPath)
    const match = /inset\(\s*[\d.]+(?:px|%)\s+[\d.]+(?:px|%)\s+[\d.]+(?:px|%)\s+([\d.]+)%\s*\)/.exec(
      clipPath,
    )
    if (!match) throw new Error(`Unexpected clipPath: ${clipPath}`)
    return Number(match[1])
  }

  // Move to 25% via keyboard and verify divider + handle align with the fitted image seam and bounds.
  await handle.focus()
  await page.keyboard.press('Home')
  for (let i = 0; i < 25; i += 1) {
    await page.keyboard.press('ArrowRight')
  }
  await expect(handle).toHaveAttribute('aria-valuenow', '25')

  const baseHandle = await handle.boundingBox()
  const baseDivider = await divider.boundingBox()
  const baseStage = await stage.boundingBox()
  const baseViewport = await viewport.boundingBox()
  if (!baseHandle || !baseDivider || !baseStage || !baseViewport) {
    throw new Error('Missing swipe bounding boxes')
  }
  // Confirm the image is narrower than the viewport so this exercises constrained alignment.
  expect(baseStage.width).toBeLessThan(baseViewport.width)
  const baseSeamX = baseStage.x + baseStage.width * 0.25
  expect(Math.abs(baseHandle.x + baseHandle.width / 2 - baseSeamX)).toBeLessThan(1.5)
  expect(Math.abs(baseDivider.x + baseDivider.width / 2 - baseSeamX)).toBeLessThan(1.5)
  expect(Math.abs(baseHandle.y + baseHandle.height / 2 - (baseViewport.y + baseViewport.height / 2))).toBeLessThan(1.5)
  // Divider vertically constrained to image bounds.
  expect(Math.abs(baseDivider.y - baseStage.y)).toBeLessThan(1.5)
  expect(Math.abs(baseDivider.y + baseDivider.height - (baseStage.y + baseStage.height))).toBeLessThan(1.5)

  // Zoom to 200% and pan horizontally and vertically within bounds.
  await page.getByRole('button', { name: 'Zoom in' }).click()
  await page.getByRole('button', { name: 'Zoom in' }).click()
  await expect(page.getByTestId('image-zoom-badge')).toHaveText('200%')

  const panStartX = baseViewport.x + baseViewport.width * 0.75
  const panStartY = baseViewport.y + baseViewport.height * 0.25
  await page.mouse.move(panStartX, panStartY)
  await page.mouse.down()
  await page.mouse.move(panStartX + 90, panStartY + 80, { steps: 6 })
  await page.mouse.up()

  const zoomedHandle = await handle.boundingBox()
  const zoomedDivider = await divider.boundingBox()
  const zoomedStage = await stage.boundingBox()
  if (!zoomedHandle || !zoomedDivider || !zoomedStage) {
    throw new Error('Missing zoomed swipe bounding boxes')
  }
  // Handle and divider line render at page scale (do not thicken/zoom).
  expect(Math.abs(zoomedHandle.width - baseHandle.width)).toBeLessThan(0.5)
  expect(Math.abs(zoomedHandle.height - baseHandle.height)).toBeLessThan(0.5)
  expect(Math.abs(zoomedDivider.width - baseDivider.width)).toBeLessThan(0.5)
  // Handle stays vertically centered in viewport; divider stays within viewport vertical bounds.
  expect(Math.abs(zoomedHandle.y + zoomedHandle.height / 2 - (baseViewport.y + baseViewport.height / 2))).toBeLessThan(1.5)
  expect(zoomedDivider.y).toBeGreaterThanOrEqual(baseViewport.y - 1)
  expect(zoomedDivider.y + zoomedDivider.height).toBeLessThanOrEqual(baseViewport.y + baseViewport.height + 1)
  // Divider, handle, and clipPath remain aligned to the zoomed/panned image seam.
  const zoomedClipPct = await readClipPercent()
  const zoomedSeamX = zoomedStage.x + zoomedStage.width * (zoomedClipPct / 100)
  expect(Math.abs(zoomedHandle.x + zoomedHandle.width / 2 - zoomedSeamX)).toBeLessThan(1.5)
  expect(Math.abs(zoomedDivider.x + zoomedDivider.width / 2 - zoomedSeamX)).toBeLessThan(1.5)

  // Zoom further (350%) and pan far right so the original 25% seam would leave the left viewport edge.
  for (let i = 0; i < 3; i += 1) {
    await page.getByRole('button', { name: 'Zoom in' }).click()
  }
  await expect(page.getByTestId('image-zoom-badge')).toHaveText('350%')
  await page.mouse.move(baseViewport.x + baseViewport.width * 0.8, baseViewport.y + baseViewport.height * 0.5)
  await page.mouse.down()
  await page.mouse.move(baseViewport.x + baseViewport.width * 0.1, baseViewport.y + baseViewport.height * 0.5, {
    steps: 8,
  })
  await page.mouse.up()

  const clampedHandle = await handle.boundingBox()
  const clampedDivider = await divider.boundingBox()
  const clampedStage = await stage.boundingBox()
  if (!clampedHandle || !clampedDivider || !clampedStage) {
    throw new Error('Missing clamped swipe bounding boxes')
  }
  const clampedDividerCenterX = clampedDivider.x + clampedDivider.width / 2
  expect(clampedDividerCenterX).toBeGreaterThanOrEqual(baseViewport.x - 1)
  expect(clampedDividerCenterX).toBeLessThanOrEqual(baseViewport.x + baseViewport.width + 1)
  const clampedClipPct = await readClipPercent()
  const clampedSeamX = clampedStage.x + clampedStage.width * (clampedClipPct / 100)
  expect(Math.abs(clampedDividerCenterX - clampedSeamX)).toBeLessThan(1.5)
  expect(Math.abs(clampedHandle.x + clampedHandle.width / 2 - clampedSeamX)).toBeLessThan(1.5)
})
