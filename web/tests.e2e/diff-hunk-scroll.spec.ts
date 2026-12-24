import { expect, type Page, test } from '@playwright/test'

const SCROLLER = '[data-testid="diff-hunk-scroll-0"] .diff-table-scroll-container'
const RAIL_ZERO = '[data-testid="diff-hunk-scroll-rail-0"]'

function isInsideViewport(rect: DOMRect, viewportWidth: number, viewportHeight: number) {
  if (rect.width <= 0 || rect.height <= 0) return false
  if (rect.bottom > viewportHeight) return false
  if (rect.right > viewportWidth) return false
  return true
}

async function scrollPaneToHunkMiddle(page: Page) {
  await page.locator('[data-testid="pane"]').evaluate((pane) => {
    const hunk = pane.querySelector<HTMLElement>('[data-testid="diff-hunk-scroll-0"]')
    if (!hunk) throw new Error('The diff hunk scroller is missing')
    const paneBox = pane.getBoundingClientRect()
    const hunkBox = hunk.getBoundingClientRect()
    pane.scrollTop += hunkBox.top - paneBox.top + hunkBox.height / 2 - paneBox.height / 2
  })
  await expect.poll(async () => page.locator(RAIL_ZERO).count()).toBe(1)
}

test.beforeEach(async ({ page }) => {
  await page.goto('/tests.e2e/diff-hunk-scroll.html')
  await expect(page.locator(SCROLLER)).toBeVisible()
})

test('keeps the hunk scroll bar inside the pane while the hunk is partly visible', async ({
  page,
}) => {
  await scrollPaneToHunkMiddle(page)

  await expect
    .poll(async () => {
      const rect = await page
        .locator(RAIL_ZERO)
        .evaluate((rail) => rail.getBoundingClientRect().toJSON())
      const viewport = page.viewportSize()
      if (!viewport) return false
      return isInsideViewport(rect, viewport.width, viewport.height) && rect.height >= 6
    })
    .toBe(true)
})

test('keeps the rail and the real scroller in sync in both directions', async ({ page }) => {
  await page.locator('[data-testid="pane"]').evaluate((pane) => {
    pane.scrollTop = 20
  })

  await page.locator(RAIL_ZERO).evaluate((rail) => {
    rail.scrollLeft = 200
  })
  await expect
    .poll(async () => page.locator(SCROLLER).evaluate((el) => el.scrollLeft))
    .toBeGreaterThanOrEqual(199)

  await page.locator(SCROLLER).evaluate((scroller) => {
    scroller.scrollLeft = 400
  })
  await expect
    .poll(async () => page.locator(RAIL_ZERO).evaluate((el) => el.scrollLeft))
    .toBeGreaterThanOrEqual(399)
})

test('places the rail at the hunk bottom edge when the hunk is at rest', async ({ page }) => {
  await page.mouse.move(200, 400)
  await page.mouse.wheel(0, 20000)

  await expect
    .poll(async () => {
      const rail = await page.locator(RAIL_ZERO).boundingBox()
      if (!rail) return false
      const blockBottom = await page
        .locator('[data-testid="diff-hunk-block-0"]')
        .evaluate((block) => block.getBoundingClientRect().bottom)
      return Math.abs(rail.y + rail.height - blockBottom) <= 2
    })
    .toBe(true)
})

test('renders no rail for a short hunk', async ({ page }) => {
  await page.goto('/tests.e2e/diff-hunk-scroll.html?variant=short')
  await expect(page.locator('[data-testid="diff-hunk-scroll-0"]')).toBeVisible()
  await expect(page.locator(RAIL_ZERO)).toHaveCount(0)
})

test('hides the native bar so each hunk has one scroll bar', async ({ page }) => {
  await expect(page.locator(RAIL_ZERO)).toHaveCount(1)
  const scrollbarWidth = await page
    .locator(SCROLLER)
    .evaluate((el) => getComputedStyle(el).scrollbarWidth)
  expect(scrollbarWidth).toBe('none')
})

test('keeps the native bar for DiffView instances outside the hunk viewer', async ({ page }) => {
  await page.goto('/tests.e2e/diff-hunk-scroll.html?other=1')
  const scroller = page.locator('[data-testid="activity-diff-viewer"] .diff-table-scroll-container')
  await expect(scroller).toBeVisible()
  const scrollbarWidth = await scroller.evaluate((el) => getComputedStyle(el).scrollbarWidth)
  expect(scrollbarWidth).toBe('thin')
})
