import { expect, type Page, test } from '@playwright/test'

async function navigateTo(page: Page, label: string) {
  await page.getByRole('button', { exact: true, name: label }).click()
}

test.beforeEach(async ({ page }) => {
  await page.route('**/api/v1/model-providers/teams/*', async (route) => {
    await route.fulfill({
      body: '[]',
      contentType: 'application/json',
      status: 200,
    })
  })
  await page.route('**/api/v1/teams/*/credentials', async (route) => {
    await route.fulfill({
      body: '[]',
      contentType: 'application/json',
      status: 200,
    })
  })
  await page.route('**/api/v1/teams/*/repositories', async (route) => {
    await route.fulfill({
      body: JSON.stringify([
        {
          branch: 'main',
          createdAt: '2026-01-01T00:00:00Z',
          id: 'repo-1',
          name: 'payments-service',
          repositoryType: 'GENERIC',
          teamId: 'team-e2e',
          updatedAt: '2026-01-01T00:00:00Z',
          url: 'https://github.com/kratis/payments-service.git',
        },
      ]),
      contentType: 'application/json',
      status: 200,
    })
  })
  await page.goto('/tests.e2e/draft-retention.html')
  await expect(page.getByRole('navigation', { name: 'Workspace navigation' })).toBeVisible()
})

test('keeps each topic composer draft across navigation', async ({ page }) => {
  await navigateTo(page, 'Topic A')
  await page.getByPlaceholder(/Type a message/i).fill('Draft for topic A')

  await navigateTo(page, 'Run A')
  await expect(page.getByPlaceholder(/Type a message/i)).toHaveCount(0)

  await navigateTo(page, 'Topic A')
  await expect(page.getByPlaceholder(/Type a message/i)).toHaveValue('Draft for topic A')

  await navigateTo(page, 'Topic B')
  await expect(page.getByPlaceholder(/Type a message/i)).toHaveValue('')

  await navigateTo(page, 'Topic A')
  await expect(page.getByPlaceholder(/Type a message/i)).toHaveValue('Draft for topic A')
})

test('keeps steering drafts per execution and restores the expanded box', async ({ page }) => {
  await navigateTo(page, 'Run A')
  await page.getByText(/Tap to steer agent or provide feedback/i).click()
  await page.getByLabel('Steering guidance input').fill('Focus on run A')

  await navigateTo(page, 'Run B')
  await expect(page.getByText(/Tap to steer agent or provide feedback/i)).toBeVisible()
  await expect(page.getByLabel('Steering guidance input')).toHaveCount(0)

  await navigateTo(page, 'Run A')
  await expect(page.getByLabel('Steering guidance input')).toHaveValue('Focus on run A')
  await expect(page.getByText(/Tap to steer agent or provide feedback/i)).toHaveCount(0)
})

test('keeps Ask Kratis template, fluent slots, and free-form draft across navigation', async ({
  page,
}) => {
  await navigateTo(page, 'Ask Kratis')
  await page.getByPlaceholder('Describe your task...').fill('Draft free-form ask')

  await page.getByText('Plan & Grill', { exact: true }).click()
  await page.getByRole('button', { name: /select repository/i }).click()
  await page.getByRole('menuitem', { name: /payments-service/i }).click()
  await page.getByPlaceholder('describe the feature...').fill('OAuth2 authentication flow')

  await navigateTo(page, 'Topic A')
  await expect(page.getByText('What can I help you build today?')).toHaveCount(0)

  await navigateTo(page, 'Ask Kratis')
  await expect(page.getByText('Plan a feature in')).toBeVisible()
  await expect(page.getByPlaceholder('describe the feature...')).toHaveValue(
    'OAuth2 authentication flow',
  )
  await expect(page.getByRole('button', { name: /payments-service/i })).toBeVisible()

  await page.getByText('Free-form', { exact: true }).click()
  await expect(page.getByPlaceholder('Describe your task...')).toHaveValue('Draft free-form ask')
})

test('keeps HITL feedback draft across navigation', async ({ page }) => {
  await navigateTo(page, 'Review')
  await page.getByRole('button', { name: 'Message to agent' }).click()
  await page.getByLabel('Message to agent').fill('Please use pnpm')

  await navigateTo(page, 'Topic A')
  await expect(page.getByText('Agent Question')).toHaveCount(0)

  await navigateTo(page, 'Review')
  await page.getByRole('button', { name: 'Message to agent' }).click()
  await expect(page.getByLabel('Message to agent')).toHaveValue('Please use pnpm')
})

test('keeps inline comment draft across navigation', async ({ page }) => {
  await navigateTo(page, 'Review')
  await page.getByRole('button', { name: 'Open comment box' }).click()
  await page.getByLabel('Write a review comment').fill('Please add a guard clause')

  await navigateTo(page, 'Topic A')
  await expect(page.getByLabel('Write a review comment')).toHaveCount(0)

  await navigateTo(page, 'Review')
  await page.getByRole('button', { name: 'Open comment box' }).click()
  await expect(page.getByLabel('Write a review comment')).toHaveValue('Please add a guard clause')
})

test('keeps drafts out of web storage and clears them on reload', async ({ page }) => {
  await navigateTo(page, 'Topic A')
  await page.getByPlaceholder(/Type a message/i).fill('Ephemeral draft')

  const storage = await page.evaluate(() =>
    JSON.stringify({ local: { ...localStorage }, session: { ...sessionStorage } }),
  )
  expect(storage).not.toContain('Ephemeral draft')

  await page.reload()
  await expect(page.getByPlaceholder(/Type a message/i)).toHaveValue('')
})
