import { expect, test } from '@playwright/test'

test('elicitation form fits and navigates at this viewport', async ({ page }, testInfo) => {
  await page.goto('/tests.e2e/elicitation.html')

  await expect(page.getByText('Question 1 of 2')).toBeVisible()
  await expect(page.getByText('The reviewer asked for a null check.')).toBeVisible()
  await expect(page.getByText('The claim is valid for src/App.tsx.')).toBeVisible()
  await expect(page.getByText(/PR feedback:/)).toHaveCount(0)
  // Fixture questions do not all carry a custom option, so the feedback field stays visible.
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

  await page.getByRole('radio', { name: /Post reply/i }).click()
  await expect(page.getByText('PR #42 · thread 4943654586')).toBeVisible()
  await expect(page.getByText('Posts the drafted reply to the review thread.')).toHaveCount(0)
  const replyBox = page.getByLabel('PR reply text')
  await expect(replyBox).toBeVisible()
  await expect(replyBox).toHaveValue('Validated at controller boundary.')
  await page.screenshot({ fullPage: true, path: testInfo.outputPath('elicitation-reply.png') })

  await page.getByRole('radio', { name: /Other/i }).click()
  const customAnswer = page.getByLabel('Evidence reviewed custom answer')
  const initialHeight = await customAnswer.evaluate(
    (element) => element.getBoundingClientRect().height,
  )
  await customAnswer.fill('Line one\nLine two\nLine three\nLine four')
  const expandedHeight = await customAnswer.evaluate(
    (element) => element.getBoundingClientRect().height,
  )
  expect(expandedHeight).toBeGreaterThan(initialHeight)
  await page.screenshot({ fullPage: true, path: testInfo.outputPath('elicitation-custom.png') })
})
