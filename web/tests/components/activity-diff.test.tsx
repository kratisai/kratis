import { render, screen } from '@testing-library/react'
import { ThemeProvider } from 'next-themes'
import { afterEach, describe, expect, it } from 'vitest'

import { ActivityDiffViewer, DiffSummaryChip } from '@/components/session/activities/activity-diff'

afterEach(() => {
  window.innerWidth = 1024
  window.dispatchEvent(new Event('resize'))
})

describe('ActivityDiffViewer', () => {
  it('renders the unified diff for an added and removed line', () => {
    render(
      <ActivityDiffViewer
        diff={{ newText: 'const value = 2', oldText: 'const value = 1', path: 'src/a.ts' }}
      />,
    )

    const viewer = screen.getByTestId('activity-diff-viewer')
    expect(viewer).toBeInTheDocument()
    expect(viewer).toHaveTextContent('const value = 1')
    expect(viewer).toHaveTextContent('const value = 2')
    expect(viewer).toHaveTextContent('src/a.ts')
  })

  it('marks the diff root with the activity-diff-viewer scope class', () => {
    render(
      <ActivityDiffViewer
        diff={{ newText: 'const value = 2', oldText: 'const value = 1', path: 'src/a.ts' }}
      />,
    )

    expect(screen.getByTestId('activity-diff-viewer')).toHaveClass('activity-diff-viewer')
  })

  it('renders both code sides when a snippet changes an inner line', () => {
    render(
      <ActivityDiffViewer
        diff={{
          newText: [
            "const alpha = 'one'",
            "const bravo = 'two'",
            "const charlie = 'three'",
            "const delta = 'new value'",
            "const echo = 'five'",
            "const foxtrot = 'six'",
            "const golf = 'seven'",
            "const hotel = 'eight'",
          ].join('\n'),
          oldText: [
            "const alpha = 'one'",
            "const bravo = 'two'",
            "const charlie = 'three'",
            "const delta = 'old value'",
            "const echo = 'five'",
            "const foxtrot = 'six'",
            "const golf = 'seven'",
            "const hotel = 'eight'",
          ].join('\n'),
          path: 'src/inner.ts',
        }}
      />,
    )

    const viewer = screen.getByTestId('activity-diff-viewer')
    expect(viewer).toHaveTextContent("const delta = 'old value'")
    expect(viewer).toHaveTextContent("const delta = 'new value'")
    expect(viewer).toHaveTextContent("const alpha = 'one'")
    expect(viewer).toHaveTextContent("const golf = 'seven'")
  })

  it('follows the surrounding theme for the diff surface', () => {
    const { container } = render(
      <ThemeProvider
        attribute="class"
        defaultTheme="dark"
        enableSystem={false}
        storageKey="kratis-test-theme"
      >
        <ActivityDiffViewer
          diff={{ newText: 'const value = 2', oldText: 'const value = 1', path: 'src/a.ts' }}
        />
      </ThemeProvider>,
    )

    expect(container.querySelector('.diff-tailwindcss-wrapper')).toHaveAttribute(
      'data-theme',
      'dark',
    )
  })

  it('shrinks the diff font on mobile viewports while staying unified', () => {
    window.innerWidth = 500
    window.dispatchEvent(new Event('resize'))

    const { container } = render(
      <ActivityDiffViewer
        diff={{ newText: 'const value = 2', oldText: 'const value = 1', path: 'src/a.ts' }}
      />,
    )

    expect(screen.getByTestId('activity-diff-viewer')).toBeInTheDocument()
    expect(container.querySelector('.unified-diff-table-wrapper')).toBeInTheDocument()
    expect(container.querySelector('.diff-style-root')).toHaveStyle({ '--diff-font-size--': '9px' })
  })

  it('renders nothing when old and new text are both empty', () => {
    const { container } = render(<ActivityDiffViewer diff={{ path: 'src/empty.ts' }} />)

    expect(container).toBeEmptyDOMElement()
  })

  it('renders nothing when both sides are identical', () => {
    const { container } = render(
      <ActivityDiffViewer
        diff={{ newText: 'same\nlines', oldText: 'same\nlines', path: 'a.ts' }}
      />,
    )

    expect(container).toBeEmptyDOMElement()
  })

  it('renders nothing when the sides differ only by the trailing newline', () => {
    const { container } = render(
      <ActivityDiffViewer
        diff={{ newText: 'same\nlines\n', oldText: 'same\nlines', path: 'a.ts' }}
      />,
    )

    expect(container).toBeEmptyDOMElement()
  })

  it('renders the path header when only oldText is present', () => {
    render(<ActivityDiffViewer diff={{ oldText: 'const gone = 1', path: 'src/old.ts' }} />)

    const viewer = screen.getByTestId('activity-diff-viewer')
    expect(viewer).toHaveTextContent('src/old.ts')
    expect(viewer).toHaveTextContent('const gone = 1')
  })
})

describe('DiffSummaryChip', () => {
  it('renders deletion and addition counts in rose and emerald', () => {
    const { container } = render(
      <DiffSummaryChip diff={{ newText: 'a\nb\nc', oldText: 'a\nremoved\nc' }} />,
    )

    const chip = container.querySelector('span.flex')
    expect(chip).not.toBeNull()
    expect(chip).toHaveTextContent('-1')
    expect(chip).toHaveTextContent('+1')
    expect(chip?.querySelector('.text-rose-600')).toHaveTextContent('-1')
    expect(chip?.querySelector('.text-emerald-600')).toHaveTextContent('+1')
  })

  it('omits the deletions side when there are only additions', () => {
    render(<DiffSummaryChip diff={{ newText: 'a\nb\nc', oldText: '' }} />)

    expect(screen.getByText('+3')).toBeInTheDocument()
    expect(screen.queryByText(/^-/)).not.toBeInTheDocument()
  })

  it('omits the additions side when there are only deletions', () => {
    render(<DiffSummaryChip diff={{ newText: '', oldText: 'a\nb' }} />)

    expect(screen.getByText('-2')).toBeInTheDocument()
    expect(screen.queryByText(/^\+/)).not.toBeInTheDocument()
  })

  it('renders nothing when the diff is empty', () => {
    const { container } = render(<DiffSummaryChip diff={{}} />)

    expect(container).toBeEmptyDOMElement()
  })
})
