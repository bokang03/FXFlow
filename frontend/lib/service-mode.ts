import { useSyncExternalStore } from "react"

// 서버가 조회만 처리할 수 있는 상태인지 여부 (백엔드 Redis 장애 시).
// 인증된 응답의 X-FxFlow-Mode 헤더와 READ_ONLY 오류 코드로 api.ts가 갱신한다.

export const SERVICE_MODE_HEADER = "X-FxFlow-Mode"
export const READ_ONLY_ERROR_CODE = "G-003"

let readOnly = false
const listeners = new Set<() => void>()

export function setReadOnlyMode(next: boolean) {
  if (readOnly === next) return
  readOnly = next
  listeners.forEach((listener) => listener())
}

function subscribe(listener: () => void) {
  listeners.add(listener)
  return () => {
    listeners.delete(listener)
  }
}

/** true면 조회만 가능하다. 화면은 입력을 유지한 채 거래 버튼만 막는다. */
export function useReadOnlyMode() {
  return useSyncExternalStore(subscribe, () => readOnly, () => false)
}
