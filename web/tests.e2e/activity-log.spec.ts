import { expect, type Page, test } from '@playwright/test'

interface ActivityLogE2E {
  appendActivities: (count: number, prefix: string) => Promise<void>
  appendHitlPrompt: () => Promise<void>
  seed: (count: number) => Promise<void>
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
