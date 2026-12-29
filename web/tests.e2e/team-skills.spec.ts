import { expect, test } from '@playwright/test'
import { mkdirSync } from 'node:fs'
import path from 'node:path'

const SCREENSHOT_DIR = path.resolve(process.cwd(), '../.kratis/test-results')

const SKILLS = [
  {
    createdAt: '2026-09-06T12:00:00Z',
    description: 'Run the project linters before every commit',
    enabled: true,
    id: 'skill-1',
    name: 'lint',
    scope: 'AGENT',
    updatedAt: '2026-09-06T12:00:00Z',
  },
  {
    createdAt: '2026-09-07T12:00:00Z',
    description: 'Write canvas SPEC documents with decisions only',
    enabled: true,
    id: 'skill-2',
    name: 'writing-a-spec',
    scope: 'PLANNING',
    updatedAt: '2026-09-07T12:00:00Z',
  },
]

test.describe('team skills scope', () => {
  test.beforeAll(() => {
    mkdirSync(SCREENSHOT_DIR, { recursive: true })
  })

  test('captures scope column, scope selector, and upload scope field', async ({ page }, testInfo) => {
    test.skip(testInfo.project.name !== 'desktop', 'desktop screenshots only')

    const errors: string[] = []
    page.on('pageerror', (error) => errors.push(error.message))

    await page.route('**/api/v1/teams/*/skills**', async (route) => {
      if (route.request().method() === 'GET') {
        await route.fulfill({ json: SKILLS })
        return
      }
      await route.fulfill({ json: SKILLS[0] })
    })

    await page.goto('/tests.e2e/team-skills.html')
    await expect(page.getByRole('table')).toBeVisible()
    await expect(page.getByRole('columnheader', { name: 'Scope' })).toBeVisible()
    await expect(page.getByRole('combobox', { name: 'Scope for lint' })).toContainText('Agent')
    await expect(page.getByRole('combobox', { name: 'Scope for writing-a-spec' })).toContainText(
      'Planning',
    )
    await page.screenshot({ path: path.join(SCREENSHOT_DIR, 'team-skills.png') })

    await page.getByRole('button', { name: 'Upload Skill' }).click()
    const dialog = page.getByRole('dialog')
    await expect(dialog.getByRole('combobox', { name: 'Scope' })).toBeVisible()
    await page.screenshot({ path: path.join(SCREENSHOT_DIR, 'team-skills-upload-dialog.png') })

    expect(errors).toEqual([])
  })
})
