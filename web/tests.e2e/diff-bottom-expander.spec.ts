import { expect, test } from '@playwright/test'

test('shows the bottom expander and loads trailing lines on click', async ({ page }) => {
  await page.goto('/tests.e2e/diff-hunk-scroll.html?variant=trailing')

  const bottom = page.locator('[data-testid="diff-expand-bottom"]')
  await expect(bottom).toBeVisible()
  await expect(bottom.getByRole('button', { name: /^Show$/i })).toBeVisible()
  await expect(bottom.getByRole('button', { name: /^More$/i })).toBeVisible()

  await bottom.getByRole('button', { name: /^Show$/i }).click()
  await expect(page.getByText('const trailingLine27 = 27')).toBeVisible()
  await expect(bottom).toBeVisible()
})

test('does not show the bottom expander for a deleted file', async ({ page }) => {
  await page.goto('/tests.e2e/diff-hunk-scroll.html?variant=deleted')

  await expect(page.locator('[data-testid="diff-hunk-viewer"]')).toBeVisible()
  await expect(page.locator('[data-testid="diff-expand-bottom"]')).toHaveCount(0)
})
