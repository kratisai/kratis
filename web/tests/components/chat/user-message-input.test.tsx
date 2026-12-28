import { render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { useState } from 'react'
import { beforeEach, describe, expect, it, vi } from 'vitest'

import { UserMessageInput } from '@/components/chat/user-message-input'
import * as useModelProvidersModule from '@/hooks/use-model-providers'
import * as useUIStoreModule from '@/store/ui-store'

vi.mock('@/hooks/use-model-providers')
vi.mock('@/store/ui-store')

function ControlledUserMessageInput({
  initial = '',
  ...props
}: Omit<React.ComponentProps<typeof UserMessageInput>, 'onChange' | 'value'> & {
  initial?: string
}) {
  const [value, setValue] = useState(initial)
  return <UserMessageInput {...props} onChange={setValue} value={value} />
}

// Helper to get the send button (the one with the Send icon)
function getSendButton() {
  const buttons = screen.getAllByRole('button')
  // Send button is the last button in the component
  return buttons[buttons.length - 1]
}

describe('UserMessageInput', () => {
  beforeEach(() => {
    vi.clearAllMocks()
    vi.mocked(useModelProvidersModule.useModelProviders).mockReturnValue({
      data: [],
      isError: false,
      isLoading: false,
    } as never)
    // Default mock: model is selected
    vi.mocked(useUIStoreModule.useUIStore).mockReturnValue({
      selectedModelName: 'gpt-4',
      selectedProviderId: 'openai-1',
    })
  })

  it('renders with placeholder', () => {
    render(<ControlledUserMessageInput onSend={vi.fn()} />)
    expect(screen.getByPlaceholderText(/type a message/i)).toBeInTheDocument()
  })

  it('renders with custom placeholder', () => {
    render(<ControlledUserMessageInput onSend={vi.fn()} placeholder="Ask something..." />)
    expect(screen.getByPlaceholderText('Ask something...')).toBeInTheDocument()
  })

  it('calls onSend with trimmed message when send button clicked', async () => {
    const onSend = vi.fn()
    const user = userEvent.setup()
    render(<ControlledUserMessageInput onSend={onSend} />)

    const textarea = screen.getByPlaceholderText(/type a message/i)
    await user.type(textarea, 'Hello world')

    await user.click(getSendButton())

    expect(onSend).toHaveBeenCalledWith('Hello world')
  })

  it('calls onSend when Enter is pressed', async () => {
    const onSend = vi.fn()
    const user = userEvent.setup()
    render(<ControlledUserMessageInput onSend={onSend} />)

    const textarea = screen.getByPlaceholderText(/type a message/i)
    await user.type(textarea, 'Hello world')
    await user.keyboard('{Enter}')

    expect(onSend).toHaveBeenCalledWith('Hello world')
  })

  it('does not send empty message', async () => {
    const onSend = vi.fn()
    const user = userEvent.setup()
    render(<ControlledUserMessageInput onSend={onSend} />)

    await user.click(getSendButton())

    expect(onSend).not.toHaveBeenCalled()
  })

  it('does not send when disabled', async () => {
    const onSend = vi.fn()
    const user = userEvent.setup()
    render(<ControlledUserMessageInput disabled onSend={onSend} />)

    const textarea = screen.getByPlaceholderText(/type a message/i)
    await user.type(textarea, 'Hello world')

    await user.click(getSendButton())

    expect(onSend).not.toHaveBeenCalled()
  })

  it('clears input after sending', async () => {
    const onSend = vi.fn()
    const user = userEvent.setup()
    render(<ControlledUserMessageInput onSend={onSend} />)

    const textarea = screen.getByPlaceholderText(/type a message/i)
    await user.type(textarea, 'Hello world')
    await user.keyboard('{Enter}')

    expect(textarea).toHaveValue('')
  })

  it('keeps the input when an async send reports failure', async () => {
    const user = userEvent.setup()
    const onSend = vi.fn(() => Promise.resolve(false))
    render(<ControlledUserMessageInput onSend={onSend} />)

    const textarea = screen.getByPlaceholderText(/type a message/i)
    await user.type(textarea, 'Hello world')
    await user.click(getSendButton())

    expect(onSend).toHaveBeenCalledWith('Hello world')
    await waitFor(() => {
      expect(textarea).toHaveValue('Hello world')
    })
  })

  it('clears the input after an async send succeeds', async () => {
    const user = userEvent.setup()
    const onSend = vi.fn(() => Promise.resolve(true))
    render(<ControlledUserMessageInput onSend={onSend} />)

    const textarea = screen.getByPlaceholderText(/type a message/i)
    await user.type(textarea, 'Hello world')
    await user.click(getSendButton())

    await waitFor(() => {
      expect(textarea).toHaveValue('')
    })
  })

  it('renders the supplied controlled value', () => {
    render(<UserMessageInput onChange={vi.fn()} onSend={vi.fn()} value="Draft text" />)
    expect(screen.getByPlaceholderText(/type a message/i)).toHaveValue('Draft text')
  })

  it('send button is disabled when input is only whitespace', async () => {
    const user = userEvent.setup()
    render(<ControlledUserMessageInput onSend={vi.fn()} />)

    const textarea = screen.getByPlaceholderText(/type a message/i)
    await user.type(textarea, '   ')

    expect(getSendButton()).toBeDisabled()
  })

  it('keeps send enabled while isWorking and shows Stop only while working', async () => {
    const user = userEvent.setup()
    const onSend = vi.fn()
    const onStop = vi.fn()
    render(<ControlledUserMessageInput isWorking onSend={onSend} onStop={onStop} />)

    expect(screen.getByLabelText('Agent working')).toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Stop agent' })).toBeInTheDocument()

    const textarea = screen.getByPlaceholderText(/type a message/i)
    await user.type(textarea, 'Hello world')

    expect(getSendButton()).not.toBeDisabled()
    await user.click(getSendButton())
    expect(onSend).toHaveBeenCalledWith('Hello world')

    await user.click(screen.getByRole('button', { name: 'Stop agent' }))
    expect(onStop).toHaveBeenCalledTimes(1)
  })

  it('does not render the Stop button while idle', () => {
    render(<ControlledUserMessageInput onSend={vi.fn()} onStop={vi.fn()} />)

    expect(screen.queryByRole('button', { name: 'Stop agent' })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: 'Send' })).toBeInTheDocument()
  })

  it('renders textarea with minimum rows', () => {
    render(<ControlledUserMessageInput onSend={vi.fn()} />)
    const textarea = screen.getByPlaceholderText(/type a message/i)
    expect(textarea).toHaveAttribute('rows', '3')
  })

  it('renders model selector inside wrapper with border', () => {
    render(<ControlledUserMessageInput onSend={vi.fn()} />)
    // The wrapper should have a border class
    const wrapper = screen.getByPlaceholderText(/type a message/i).closest('.border-2')
    expect(wrapper).toBeInTheDocument()
  })

  it('send button is disabled when no model is selected', async () => {
    // Override the mock to have no model selected
    vi.mocked(useUIStoreModule.useUIStore).mockReturnValue({
      selectedModelName: null,
      selectedProviderId: null,
    })

    const user = userEvent.setup()
    const onSend = vi.fn()
    render(<ControlledUserMessageInput onSend={onSend} />)

    const textarea = screen.getByPlaceholderText(/type a message/i)
    await user.type(textarea, 'Hello world')

    expect(getSendButton()).toBeDisabled()
    expect(onSend).not.toHaveBeenCalled()
  })

  it('send button is disabled when only providerId is missing', async () => {
    vi.mocked(useUIStoreModule.useUIStore).mockReturnValue({
      selectedModelName: 'gpt-4',
      selectedProviderId: null,
    })

    const user = userEvent.setup()
    const onSend = vi.fn()
    render(<ControlledUserMessageInput onSend={onSend} />)

    const textarea = screen.getByPlaceholderText(/type a message/i)
    await user.type(textarea, 'Hello world')

    expect(getSendButton()).toBeDisabled()
    expect(onSend).not.toHaveBeenCalled()
  })

  it('send button is disabled when only modelName is missing', async () => {
    vi.mocked(useUIStoreModule.useUIStore).mockReturnValue({
      selectedModelName: null,
      selectedProviderId: 'openai-1',
    })

    const user = userEvent.setup()
    const onSend = vi.fn()
    render(<ControlledUserMessageInput onSend={onSend} />)

    const textarea = screen.getByPlaceholderText(/type a message/i)
    await user.type(textarea, 'Hello world')

    expect(getSendButton()).toBeDisabled()
    expect(onSend).not.toHaveBeenCalled()
  })
})
