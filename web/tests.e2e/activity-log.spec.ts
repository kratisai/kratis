import { expect, type Page, test } from '@playwright/test'

interface ActivityLogE2E {
  appendActivities: (count: number, prefix: string) => Promise<void>
  appendHitlPrompt: () => Promise<void>
  seed: (count: number) => Promise<void>
  seedDiffs: () => Promise<void>
  seedImages: () => Promise<void>
  seedQuestionPending: () => Promise<void>
  seedQuestionStates: () => Promise<void>
  simulateInPlaceTokenRefresh: () => Promise<{ activities: number; methods: string[] }>
}

interface ScrollMetrics {
  clientHeight: number
  scrollHeight: number
  scrollTop: number
}

async function isWindowScroll(page: Page) {
  return page.evaluate(() => window.innerWidth < 768)
}

async function scrollMetrics(page: Page): Promise<ScrollMetrics> {
  if (await isWindowScroll(page)) {
    return page.evaluate(() => ({
      clientHeight: window.innerHeight,
      scrollHeight: document.documentElement.scrollHeight,
      scrollTop: window.scrollY,
    }))
  }
  return page.locator('#activity-scroll').evaluate((element) => ({
    clientHeight: element.clientHeight,
    scrollHeight: element.scrollHeight,
    scrollTop: element.scrollTop,
  }))
}

async function scrollTo(page: Page, top: 'bottom' | 'top') {
  if (await isWindowScroll(page)) {
    await page.evaluate((position) => {
      const target =
        position === 'top'
          ? 0
          : Math.max(0, document.documentElement.scrollHeight - window.innerHeight)
      window.scrollTo({ behavior: 'auto', top: target })
      window.dispatchEvent(new Event('scroll'))
    }, top)
    return
  }
  await page.locator('#activity-scroll').evaluate((element, position) => {
    element.scrollTop = position === 'top' ? 0 : element.scrollHeight
    element.dispatchEvent(new Event('scroll'))
  }, top)
}

async function seed(page: Page, count: number) {
  await page.evaluate(async (seedCount) => {
    await (window as unknown as { __activityLogE2E: ActivityLogE2E }).__activityLogE2E.seed(seedCount)
  }, count)
}

async function seedDiffs(page: Page) {
  await page.evaluate(async () => {
    await (
      window as unknown as { __activityLogE2E: ActivityLogE2E }
    ).__activityLogE2E.seedDiffs()
  })
}

async function seedImages(page: Page) {
  await page.evaluate(async () => {
    await (
      window as unknown as { __activityLogE2E: ActivityLogE2E }
    ).__activityLogE2E.seedImages()
  })
}

test.beforeEach(async ({ page }) => {
  await page.goto('/tests.e2e/activity-log.html')
  await expect(page.getByText('No activity yet')).toBeVisible()
})

test('virtualizes a large replayed activity log and lands at the bottom', async ({ page }) => {
  await seed(page, 1500)

  await expect(page.getByText('Replay thought 1499')).toBeVisible()
  await expect(page.getByText('Replay thought 0')).toHaveCount(0)
  expect(await page.locator('[data-activity-id]').count()).toBeLessThan(120)

  const metrics = await scrollMetrics(page)
  expect(metrics.scrollHeight).toBeGreaterThan(metrics.clientHeight)
  expect(metrics.scrollTop + metrics.clientHeight).toBeGreaterThanOrEqual(metrics.scrollHeight - 80)
})

test('keeps the log at the bottom for new activities but not after the user scrolls up', async ({
  page,
}) => {
  await seed(page, 120)

  await scrollTo(page, 'top')
  await page.evaluate(async () => {
    await (window as unknown as { __activityLogE2E: ActivityLogE2E }).__activityLogE2E.appendActivities(
      10,
      'scroll-up',
    )
  })
  await expect.poll(async () => (await scrollMetrics(page)).scrollTop).toBeLessThan(50)

  await scrollTo(page, 'bottom')
  await page.evaluate(async () => {
    await (window as unknown as { __activityLogE2E: ActivityLogE2E }).__activityLogE2E.appendActivities(
      10,
      'back-to-bottom',
    )
  })
  await expect
    .poll(async () => {
      const metrics = await scrollMetrics(page)
      return metrics.scrollHeight - metrics.scrollTop - metrics.clientHeight
    })
    .toBeLessThanOrEqual(80)
})

test('keeps collapsed rows compact until expand all is used', async ({ page }) => {
  await seed(page, 40)

  await expect(page.getByText('SECRET_OUTPUT')).toHaveCount(0)
  await page.getByRole('button', { name: 'Expand all activities' }).click()
  await scrollTo(page, 'bottom')
  await expect(page.getByText('SECRET_OUTPUT')).toBeVisible()
})

test('scrolls a HITL prompt into view when it arrives', async ({ page }) => {
  await seed(page, 80)

  await page.evaluate(async () => {
    await (window as unknown as { __activityLogE2E: ActivityLogE2E }).__activityLogE2E.appendHitlPrompt()
  })

  await expect(page.getByText('Agent Question')).toBeVisible()
})

test('keeps activities when the socket re-authenticates in place', async ({ page }) => {
  const result = await page.evaluate(async () =>
    (window as unknown as { __activityLogE2E: ActivityLogE2E }).__activityLogE2E.simulateInPlaceTokenRefresh(),
  )

  expect(result.methods).toEqual(['auth'])
  expect(result.activities).toBe(1)
})

test('zooms, resets, and pages image attachments in the dialog', async ({ page }) => {
  await seedImages(page)

  await page.getByRole('button', { name: 'Open image 1: E2E screenshot 1' }).click()
  const dialog = page.getByRole('dialog')
  await expect(dialog.getByText('100%')).toBeVisible()
  const zoomIn = dialog.getByRole('button', { name: 'Zoom in' })
  const zoomOut = dialog.getByRole('button', { name: 'Zoom out' })
  await expect(zoomOut).toBeDisabled()

  await zoomIn.click()
  await expect(dialog.getByText('150%')).toBeVisible()
  await zoomIn.click()
  await expect(dialog.getByText('200%')).toBeVisible()
  await expect(dialog.getByRole('button', { name: 'Reset zoom' })).toBeEnabled()

  await dialog.getByRole('button', { name: 'Reset zoom' }).click()
  await expect(dialog.getByText('100%')).toBeVisible()
  await expect(dialog.getByRole('button', { name: 'Reset zoom' })).toBeDisabled()

  await zoomIn.click()
  await zoomIn.click()
  await dialog.getByRole('button', { name: 'Next image' }).click()
  await expect(dialog.getByText('E2E screenshot 2')).toBeVisible()
  await expect(dialog.getByText('100%')).toBeVisible()

  const viewport = dialog.getByTestId('attachment-viewport')
  await viewport.dblclick()
  await expect(dialog.getByText('200%')).toBeVisible()
  await viewport.dblclick()
  await expect(dialog.getByText('100%')).toBeVisible()

  await zoomIn.focus()
  await page.keyboard.press('+')
  await expect(dialog.getByText('150%')).toBeVisible()
  await page.keyboard.press('0')
  await expect(dialog.getByText('100%')).toBeVisible()
})

test('renders activity diffs without visible line numbers in light and dark mode', async ({
  page,
}, testInfo) => {
  await seedDiffs(page)
  await page.evaluate(() => {
    const scroller = document.getElementById('activity-scroll')
    if (scroller) {
      scroller.style.height = 'auto'
      scroller.style.overflowY = 'visible'
    }
  })

  const viewers = page.getByTestId('activity-diff-viewer')
  await expect(viewers).toHaveCount(2)
  await expect(viewers.first()).toBeVisible()
  await expect(viewers.first()).toContainText("const delta = 'old value'")
  await expect(viewers.first()).toContainText("const delta = 'new value'")
  await expect(viewers.last()).toContainText("updated whiskey value")
  await expect(viewers.last()).toContainText('src/long-snippet.ts')

  const visibleDigitTexts = await page.evaluate(() => {
    const roots = [...document.querySelectorAll('[data-testid="activity-diff-viewer"]')]
    const isVisible = (element: Element) => {
      const style = getComputedStyle(element)
      if (style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') {
        return false
      }
      return element.getClientRects().length > 0
    }
    return roots.flatMap((root) =>
      [...root.querySelectorAll('*')]
        .filter((element) => /^\d+$/.test(element.textContent.trim()) && isVisible(element))
        .map((element) => element.outerHTML.slice(0, 200)),
    )
  })
  expect(visibleDigitTexts).toEqual([])

  const hunkHeaderVisible = await page.evaluate(() => {
    const roots = [...document.querySelectorAll('[data-testid="activity-diff-viewer"]')]
    return roots.some((root) => {
      const walker = document.createTreeWalker(root, NodeFilter.SHOW_TEXT)
      for (let node = walker.nextNode(); node; node = walker.nextNode()) {
        if (!node.textContent?.includes('@@')) continue
        const parent = node.parentElement
        if (!parent) continue
        const style = getComputedStyle(parent)
        if (
          parent.getClientRects().length > 0 &&
          style.display !== 'none' &&
          style.visibility !== 'hidden'
        ) {
          return true
        }
      }
      return false
    })
  })
  expect(hunkHeaderVisible).toBe(false)

  await page.screenshot({
    fullPage: true,
    path: testInfo.outputPath('activity-diff-light.png'),
  })
  await page.evaluate(() => {
    document.documentElement.classList.add('dark')
  })
  await page.screenshot({
    fullPage: true,
    path: testInfo.outputPath('activity-diff-dark.png'),
  })
  await page.evaluate(() => {
    document.documentElement.classList.remove('dark')
  })
})

test('renders resolved question states in light and dark mode', async ({ page }, testInfo) => {
  await page.evaluate(async () => {
    await (
      window as unknown as { __activityLogE2E: ActivityLogE2E }
    ).__activityLogE2E.seedQuestionStates()
  })
  await scrollTo(page, 'top')
  await page.evaluate(() => {
    const scroller = document.getElementById('activity-scroll')
    if (scroller) {
      scroller.style.height = 'auto'
      scroller.style.overflowY = 'visible'
    }
  })

  const titles = [
    'Question answered: Choose a deployment target',
    'Question answered: Confirm release checks',
    'Question declined: Approve production deploy',
    'Question cancelled: Run database migration',
    'Question timed out: Pick a rollback window',
    'Question cancelled by system: Check dependency approval',
    'Question answered: Name the preview environment',
    'Question answered: Suggest a workflow improvement',
    'Question answered: Reply to review thread',
    'Plan',
    'pnpm test --runInBand activity-log',
    'read web/src/components/session/execution-activity-log.tsx',
  ]
  for (const title of titles) {
    await expect(page.getByText(title, { exact: true })).toBeVisible()
  }
  await expect(page.getByText('Rollback window', { exact: true })).toBeVisible()
  await expect(page.getByText('When should the rollback run?', { exact: true })).toBeVisible()
  await expect(page.getByText(/Roll back immediately/)).toBeVisible()
  await expect(page.getByText(/Wait for next window/)).toBeVisible()
  await expect(page.getByText('Not answered — Timed out')).toBeVisible()
  await expect(page.locator('[data-activity-id]')).toHaveCount(12)
  await expect(
    page.locator('[data-activity-accent="question"] [class~="bg-blue-500"]').first(),
  ).toBeVisible()
  await expect(page.locator('[data-activity-accent="question"] .lucide-circle-question-mark').first()).toBeVisible()
  await expect(
    page.locator('[data-activity-accent="plan"] [class~="bg-cyan-500/70"]').first(),
  ).toBeVisible()
  await expect(
    page.locator('[data-testid="plan-entries"] [class~="text-cyan-500"]').first(),
  ).toBeVisible()

  await page.screenshot({
    fullPage: true,
    path: testInfo.outputPath('question-states-light.png'),
  })

  await page.evaluate(() => {
    document.documentElement.classList.add('dark')
  })
  await page.screenshot({
    fullPage: true,
    path: testInfo.outputPath('question-states-dark.png'),
  })

  await page.evaluate(() => {
    document.documentElement.classList.remove('dark')
  })
  await page.evaluate(async () => {
    await (
      window as unknown as { __activityLogE2E: ActivityLogE2E }
    ).__activityLogE2E.seedQuestionPending()
  })
  await expect(page.getByText('Agent Question')).toBeVisible()
  const pendingCard = page.locator('[class~="border-blue-500/40"]')
  await expect(pendingCard).toBeVisible()
  await expect(pendingCard).toHaveClass(/bg-blue-50\/60/)
})
