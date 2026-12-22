import { useCallback, useRef } from "react"

function createIdempotencyKey() {
  if (typeof crypto !== "undefined" && crypto.randomUUID) {
    return crypto.randomUUID()
  }

  return Math.random().toString(36).substring(2) + Date.now().toString(36)
}

/**
 * 견적별 멱등 키. 같은 견적으로 다시 요청하면(응답 유실 후 재클릭 등) 같은 키를 돌려주므로
 * 서버가 새로 처리하지 않고 처음 결과를 돌려준다. 견적이 바뀌면 새 키를 만든다.
 */
export function useIdempotencyKey() {
  const current = useRef<{ quoteId: string; key: string } | null>(null)

  return useCallback((quoteId: string) => {
    if (current.current?.quoteId !== quoteId) {
      current.current = { quoteId, key: createIdempotencyKey() }
    }
    return current.current.key
  }, [])
}
