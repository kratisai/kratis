import { QueryClient, QueryClientProvider } from "@tanstack/react-query"
import { fireEvent, render, screen, waitFor } from "@testing-library/react"
import userEvent from "@testing-library/user-event"
import { beforeEach, describe, expect, it, vi } from "vitest"

import { AskKratisView } from "@/components/views/ask-kratis-view"
import { useDraftStore } from "@/store/draft-store"

import { setAuthenticated, setUnauthenticated } from "../../support/test-render"

// Mock dependencies - must be before imports
vi.mock("@/store/ui-store", () => ({
  useUIStore: vi.fn(() => ({
    selectedModelName: "gpt-4o",
    selectedProviderId: "openai",
  })),
}))

vi.mock("@/store/websocket-store", () => ({
  useWebSocketStore: vi.fn((selector) =>
    selector({
      connect: vi.fn(),
      disconnect: vi.fn(),
      error: null,
      isConnected: true,
      isConnecting: false,
    }),
  ),
}))

const mockStartChat = vi.fn()
vi.mock("@/hooks/use-start-chat", () => ({
  useStartChat: vi.fn(() => ({
    isCreating: false,
    startChat: mockStartChat,
  })),
}))

vi.mock("@/store/chat-store", () => ({
  useChatStore: vi.fn((selector) =>
    selector({
      addMessage: vi.fn(),
      currentChatId: null,
      messages: {},
      sendMessage: vi.fn(),
    }),
  ),
}))

vi.mock("@/hooks/use-repositories", () => ({
  useRepositories: vi.fn(() => ({
    data: [
      { id: "repo-1", name: "backend-core" },
      { id: "repo-2", name: "frontend-web" },
    ],
    isLoading: false,
  })),
}))

vi.mock("@tanstack/react-router", async () => {
  const actual = await vi.importActual("@tanstack/react-router")
  return {
    ...actual,
    useNavigate: vi.fn(() => vi.fn()),
    useParams: vi.fn(() => ({})),
  }
})

const queryClient = new QueryClient({
  defaultOptions: {
    queries: { retry: false },
  },
})

function renderWithProviders(ui: React.ReactElement) {
  return render(ui, { wrapper: Wrapper })
}

function Wrapper({ children }: { children: React.ReactNode }) {
  return <QueryClientProvider client={queryClient}>{children}</QueryClientProvider>
}

describe("AskKratisView", () => {
  beforeEach(() => {
    vi.clearAllMocks()
    useDraftStore.setState({ drafts: {} })
    setUnauthenticated()
  })

  it("renders without crashing", () => {
    setAuthenticated({ teamId: "team-1" })
    renderWithProviders(<AskKratisView />)

    expect(screen.getByText("What can I help you build today?")).toBeTruthy()
  })

  it("displays workflow template cards", () => {
    setAuthenticated({ teamId: "team-1" })
    renderWithProviders(<AskKratisView />)

    expect(screen.getByText("Free-form")).toBeTruthy()
    expect(screen.getByText("Plan & Grill")).toBeTruthy()
    expect(screen.getByText("Investigate Error")).toBeTruthy()
    expect(screen.getByText("Architecture Audit")).toBeTruthy()
  })

  it("switches to Plan & Grill fluent sentence builder when clicked", () => {
    setAuthenticated({ teamId: "team-1" })
    renderWithProviders(<AskKratisView />)

    const planCard = screen.getByText("Plan & Grill")
    fireEvent.click(planCard)

    expect(screen.getByText("Plan a feature in")).toBeTruthy()
    expect(screen.getByText("to implement")).toBeTruthy()
    expect(screen.getByText("and challenge my architectural assumptions.")).toBeTruthy()
  })

  it("switches to Investigate Error fluent sentence builder when clicked", () => {
    setAuthenticated({ teamId: "team-1" })
    renderWithProviders(<AskKratisView />)

    const errorCard = screen.getByText("Investigate Error")
    fireEvent.click(errorCard)

    expect(screen.getByText("Diagnose an issue in")).toBeTruthy()
    expect(screen.getByText("with symptoms")).toBeTruthy()
    expect(screen.getByText("and stack trace")).toBeTruthy()
  })

  it("clears the selected template and fluent slots after a successful send", async () => {
    const user = userEvent.setup()
    setAuthenticated({ teamId: "team-1" })
    mockStartChat.mockResolvedValue(true)
    renderWithProviders(<AskKratisView />)

    await user.click(screen.getByText("Plan & Grill"))
    await user.click(screen.getByRole("button", { name: /select repository/i }))
    await user.click(await screen.findByRole("menuitem", { name: /backend-core/i }))
    fireEvent.change(screen.getByPlaceholderText("describe the feature..."), {
      target: { value: "OAuth2 authentication flow" },
    })
    await user.click(screen.getByRole("button", { name: /send/i }))

    await waitFor(() => {
      expect(mockStartChat).toHaveBeenCalledWith(
        expect.stringContaining("OAuth2 authentication flow"),
      )
    })
    await waitFor(() => {
      expect(screen.getByPlaceholderText("Describe your task...")).toHaveValue("")
    })

    await user.click(screen.getByText("Plan & Grill"))
    expect(await screen.findByRole("button", { name: /select repository/i })).toBeTruthy()
    expect(screen.getByPlaceholderText("describe the feature...")).toHaveValue("")
  })

  it("keeps the template and fluent slots when an async send fails", async () => {
    const user = userEvent.setup()
    setAuthenticated({ teamId: "team-1" })
    mockStartChat.mockResolvedValue(false)
    renderWithProviders(<AskKratisView />)

    await user.click(screen.getByText("Plan & Grill"))
    await user.click(screen.getByRole("button", { name: /select repository/i }))
    await user.click(await screen.findByRole("menuitem", { name: /backend-core/i }))
    fireEvent.change(screen.getByPlaceholderText("describe the feature..."), {
      target: { value: "OAuth2 authentication flow" },
    })
    await user.click(screen.getByRole("button", { name: /send/i }))

    await waitFor(() => {
      expect(mockStartChat).toHaveBeenCalledTimes(1)
    })
    expect(screen.getByText("Plan a feature in")).toBeTruthy()
    expect(screen.getByRole("button", { name: /backend-core/i })).toBeTruthy()
    expect(screen.getByPlaceholderText("describe the feature...")).toHaveValue(
      "OAuth2 authentication flow",
    )
  })

  it("keeps the free-form composer when an async send fails", async () => {
    const user = userEvent.setup()
    setAuthenticated({ teamId: "team-1" })
    mockStartChat.mockResolvedValue(false)
    renderWithProviders(<AskKratisView />)

    const composer = screen.getByPlaceholderText("Describe your task...")
    fireEvent.change(composer, { target: { value: "Draft task" } })
    await user.click(screen.getByRole("button", { name: "Send" }))

    await waitFor(() => {
      expect(mockStartChat).toHaveBeenCalledWith("Draft task")
    })
    expect(composer).toHaveValue("Draft task")
  })
})
