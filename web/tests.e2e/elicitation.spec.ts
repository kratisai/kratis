import { expect, test } from '@playwright/test'

test('elicitation form fits and navigates at this viewport', async ({ page }, testInfo) => {
  await page.goto('/tests.e2e/elicitation.html')

  await expect(page.getByText('Question 1 of 2')).toBeVisible()
  // Fixture questions carry no custom option, so the feedback field stays visible.
  await expect(page.getByRole('button', { name: 'Message to agent' })).toBeVisible()
  const overflow = await page.evaluate(
    () => document.documentElement.scrollWidth - document.documentElement.clientWidth,
  )
  expect(overflow).toBeLessThanOrEqual(1)

  await expect(page.getByRole('button', { name: 'Next' })).toBeInViewport()
  await page.getByRole('button', { name: 'Next' }).click()
  await expect(page.getByText('Question 2 of 2')).toBeVisible()
  await expect(page.getByRole('button', { name: 'Submit all' })).toBeInViewport()

  await page.screenshot({ fullPage: true, path: testInfo.outputPath('elicitation.png') })
})
