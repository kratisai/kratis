import { expect, test } from '@playwright/test'
import { mkdirSync } from 'node:fs'
import path from 'node:path'

const SCREENSHOT_DIR = path.resolve(process.cwd(), '../.kratis')
const CHAT_ID = 'chat-steer'

test.describe('chat steering and hard cancel', () => {
  test.beforeAll(() => {
    mkdirSync(SCREENSHOT_DIR, { recursive: true })
  })

  test('captures composer, pending steer, settled steer, stop retract, and reload states', async ({
    page,
  }, testInfo) => {
    test.skip(testInfo.project.name !== 'desktop', 'desktop screenshots only')

    const errors: string[] = []
    page.on('pageerror', (error) => errors.push(error.message))

    await page.goto('/tests.e2e/chat-steering.html')
    const textarea = page.getByPlaceholder(/Type a message/i)
    await expect(page.getByText('I reviewed the current schema and outlined the migration steps.')).toBeVisible()
    await expect(textarea).toBeVisible()

    await textarea.fill('Create the rollout plan')
    await textarea.press('Enter')
    await expect(page.getByTestId('pending-message')).toContainText('Create the rollout plan')
    await page.evaluate(() => {
      const api = window.__chatSteeringE2E
      api.emitMessage('Create the rollout plan', 'user-turn-2')
      api.emitTelemetry('Reviewing deployment configuration', 'task-1', 'read_file')
    })

    await expect(page.getByTestId('agent-working-block')).toContainText('Reviewing deployment configuration')
    await expect(page.getByRole('button', { name: 'Stop agent' })).toBeVisible()
    await expect(page.getByLabel('Agent working')).toBeVisible()
    await textarea.fill('Keep the legacy queue until cutover finishes')
    await expect(page.getByRole('button', { name: 'Send' })).toBeEnabled()
    await page.screenshot({ path: path.join(SCREENSHOT_DIR, '01-composer-while-working.png') })

    await textarea.press('Enter')
    await expect(page.getByTestId('pending-message')).toContainText(
      'Keep the legacy queue until cutover finishes',
    )
    await expect(page.getByText('Keep the legacy queue until cutover finishes')).toHaveCount(1)
    await page.screenshot({ path: path.join(SCREENSHOT_DIR, '02-pending-steer-bubble.png') })

    await page.evaluate(() => {
      const api = window.__chatSteeringE2E
      api.emitMessage('Keep the legacy queue until cutover finishes', 'user-steer-1')
      api.emitChunk('I will keep the legacy queue in place during cutover.', 'assistant-live-2')
    })
    await expect(page.getByTestId('pending-message')).toHaveCount(0)
    await expect(page.getByText('Keep the legacy queue until cutover finishes')).toBeVisible()
    const liveOrder = await page.evaluate(() => {
      const text = document.querySelector('[data-testid="design-chat-history"]')?.textContent ?? ''
      return {
        assistant: text.indexOf('I will keep the legacy queue in place during cutover.'),
        steer: text.indexOf('Keep the legacy queue until cutover finishes'),
      }
    })
    expect(liveOrder.steer).toBeGreaterThan(-1)
    expect(liveOrder.steer).toBeLessThan(liveOrder.assistant)
    await page.screenshot({ path: path.join(SCREENSHOT_DIR, '03-settled-steer.png') })

    await textarea.fill('Also update the runbook')
    await textarea.press('Enter')
    await expect(page.getByTestId('pending-message')).toContainText('Also update the runbook')
    await page.getByRole('button', { name: 'Stop agent' }).click()

    await expect(page.getByTestId('pending-message')).toHaveCount(0)
    await expect(page.getByText('I will keep the legacy queue in place during cutover.')).toHaveCount(0)
    await expect(page.getByRole('button', { name: 'Stop agent' })).toHaveCount(0)
    await expect(page.getByLabel('Agent working')).toHaveCount(0)
    await textarea.fill('Start a fresh plan')
    await expect(page.getByRole('button', { name: 'Send' })).toBeEnabled()
    const cancelRequest = await page.evaluate(
      (chatId) =>
        window.__chatSteeringE2E
          .getState()
          .sentRequests.find(
            (request) => request.method === 'chat.cancel' && request.params.chatId === chatId,
          ),
      CHAT_ID,
    )
    expect(cancelRequest?.params.teamId).toBe('team-e2e')
    await page.screenshot({ path: path.join(SCREENSHOT_DIR, '04-stop-and-retract.png') })

    await page.reload()
    expect(await page.evaluate(() => window.__chatSteeringE2E.getState().replayedAfterCancel)).toBe(
      true,
    )
    await expect(page.getByText('I reviewed the current schema and outlined the migration steps.')).toBeVisible()
    await expect(page.getByText('Create the rollout plan')).toHaveCount(0)
    await expect(page.getByText('Keep the legacy queue until cutover finishes')).toHaveCount(0)
    await expect(page.getByTestId('agent-working-block')).toHaveCount(0)
    await expect(page.getByRole('button', { name: 'Stop agent' })).toHaveCount(0)
    await expect(page.getByLabel('Agent working')).toHaveCount(0)
    const replayedLastRow = await page.evaluate(() => {
      const rows = Array.from(
        document.querySelectorAll('[data-testid="design-chat-history"] [data-slot="card"]'),
      )
      return rows.at(-1)?.textContent ?? ''
    })
    expect(replayedLastRow).toContain('I reviewed the current schema and outlined the migration steps.')
    await page.screenshot({ path: path.join(SCREENSHOT_DIR, '05-reload-after-cancel.png') })

    expect(errors).toEqual([])
  })
})
