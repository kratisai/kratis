import { expect, type Page, test } from '@playwright/test'
import { mkdirSync } from 'node:fs'
import path from 'node:path'

const SCREENSHOT_DIR = path.resolve(process.cwd(), '../.kratis/test-results')

async function expectNoHorizontalOverflow(page: Page) {
  const overflow = await page.evaluate(
    () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
  )
  expect(overflow).toBeLessThanOrEqual(1)
}

async function openFixture(page: Page, state: string) {
  await page.goto(`/tests.e2e/publish-rebase-gate.html?state=${state}`)
  await expect(page.getByRole('dialog')).toBeVisible()
}

function trackPageErrors(page: Page) {
  const errors: string[] = []
  page.on('pageerror', (error) => errors.push(error.message))
  return errors
}

test.describe('publish rebase gate', () => {
  test('shows the mechanical gate with one action and advances to the form', async ({ page }) => {
    const errors = trackPageErrors(page)
    await openFixture(page, 'mechanical')

    await expect(
      page.getByText('main has 4 new commits. Rebase required before publish.'),
    ).toBeVisible()
    await expect(page.getByRole('button', { name: 'Rebase onto main' })).toHaveCount(1)
    await expect(page.getByRole('button', { name: /ask the agent/i })).toHaveCount(0)
    await expect(page.getByLabel(/branch name/i)).toHaveCount(0)
    await expectNoHorizontalOverflow(page)

    await page.getByRole('button', { name: 'Rebase onto main' }).click()
    await expect(page.getByLabel(/branch name/i)).toBeVisible()
    await expect(page.getByRole('button', { name: 'Create Pull Request' })).toBeVisible()
    await expect(page.getByRole('button', { name: 'Rebase onto main' })).toHaveCount(0)
    await expectNoHorizontalOverflow(page)
    expect(errors).toEqual([])
  })

  test('shows only the agent means for an AGENT verdict', async ({ page }) => {
    const errors = trackPageErrors(page)
    await openFixture(page, 'agent')

    await expect(
      page.getByText(/main has 4 new commits\. The agent must rebase before publish\./),
    ).toBeVisible()
    await expect(
      page.getByText(
        /The rebase conflicts in web\/src\/components\/session\/diff\/publish-modal\.tsx\./,
      ),
    ).toBeVisible()
    await expect(
      page.getByRole('button', { name: 'Ask the agent to rebase and retest' }),
    ).toHaveCount(1)
    await expect(page.getByRole('button', { name: /rebase onto main/i })).toHaveCount(0)
    await expect(page.getByLabel(/branch name/i)).toHaveCount(0)
    await expectNoHorizontalOverflow(page)

    await page.getByRole('button', { name: 'Ask the agent to rebase and retest' }).click()
    await expect
      .poll(async () => page.evaluate(() => window.__publishRebaseGate.getRebaseAndRetestCalls()))
      .toBe(1)
    expect(errors).toEqual([])
  })

  test('re-gates to the agent after a mechanical conflict without automatic escalation', async ({
    page,
  }) => {
    const errors = trackPageErrors(page)
    await openFixture(page, 'regated')

    await page.getByRole('button', { name: 'Rebase onto main' }).click()

    await expect(
      page.getByText(/A mechanical rebase is no longer possible onto origin\/main\./),
    ).toBeVisible()
    await expect(
      page.getByText(/web\/src\/components\/session\/diff\/publish-modal\.tsx/),
    ).toBeVisible()
    await expect(
      page.getByRole('button', { name: 'Ask the agent to rebase and retest' }),
    ).toBeVisible()
    await expect(page.getByRole('button', { name: /rebase onto main/i })).toHaveCount(0)
    await expect
      .poll(async () => page.evaluate(() => window.__publishRebaseGate.getRebaseAndRetestCalls()))
      .toBe(0)
    await expectNoHorizontalOverflow(page)
    expect(errors).toEqual([])
  })
})

test.describe('publish dialog visual screenshots', () => {
  test.beforeAll(() => {
    mkdirSync(SCREENSHOT_DIR, { recursive: true })
  })

  test('captures the required publish states', async ({ page }, testInfo) => {
    test.skip(testInfo.project.name !== 'desktop', 'desktop screenshots only')
    const errors = trackPageErrors(page)

    await openFixture(page, 'mechanical')
    await expect(
      page.getByText('main has 4 new commits. Rebase required before publish.'),
    ).toBeVisible()
    await page.screenshot({
      animations: 'disabled',
      path: path.join(SCREENSHOT_DIR, 'publish-gate-mechanical.png'),
    })

    await openFixture(page, 'agent')
    await expect(
      page.getByRole('button', { name: 'Ask the agent to rebase and retest' }),
    ).toBeVisible()
    await page.screenshot({
      animations: 'disabled',
      path: path.join(SCREENSHOT_DIR, 'publish-gate-agent.png'),
    })

    await openFixture(page, 'regated')
    await page.getByRole('button', { name: 'Rebase onto main' }).click()
    await expect(
      page.getByText(/A mechanical rebase is no longer possible onto origin\/main\./),
    ).toBeVisible()
    await page.screenshot({
      animations: 'disabled',
      path: path.join(SCREENSHOT_DIR, 'publish-gate-regated.png'),
    })

    await openFixture(page, 'mechanical')
    await page.getByRole('button', { name: 'Rebase onto main' }).click()
    await expect(page.getByLabel(/branch name/i)).toBeVisible()
    await page.screenshot({
      animations: 'disabled',
      path: path.join(SCREENSHOT_DIR, 'publish-form.png'),
    })

    await page.getByRole('button', { name: 'Create Pull Request' }).click()
    await expect(page.getByText('Pull Request Created Successfully')).toBeVisible()
    await page.screenshot({
      animations: 'disabled',
      path: path.join(SCREENSHOT_DIR, 'publish-outcome.png'),
    })
    expect(errors).toEqual([])
  })
})
