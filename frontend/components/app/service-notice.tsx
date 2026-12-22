"use client"

import { useEffect } from "react"
import { Info } from "lucide-react"
import { Button } from "@/components/ui/button"
import { apiRequest } from "@/lib/api"
import { useReadOnlyMode } from "@/lib/service-mode"
import { cn } from "@/lib/utils"

const RECOVERY_CHECK_INTERVAL_MS = 15_000

/** 조회만 가능한 동안 화면 위쪽에 안내를 띄우고, 복구되면 스스로 사라진다. */
export function ReadOnlyNotice() {
  const readOnly = useReadOnlyMode()

  useEffect(() => {
    if (!readOnly) return
    // 응답 헤더로 상태가 갱신되므로 결과 값은 쓰지 않는다.
    const intervalId = window.setInterval(() => {
      apiRequest("GET", "/api/v1/wallets").catch(() => {})
    }, RECOVERY_CHECK_INTERVAL_MS)
    return () => window.clearInterval(intervalId)
  }, [readOnly])

  if (!readOnly) return null

  return (
    <div
      role="status"
      className="mb-6 flex items-start gap-3 rounded-2xl border border-amber-500/40 bg-amber-500/10 p-4"
    >
      <Info className="mt-0.5 size-5 shrink-0 text-amber-600" />
      <div className="text-sm">
        <p className="font-semibold">지금은 환전·송금을 잠시 이용할 수 없어요</p>
        <p className="mt-0.5 text-muted-foreground">
          잔액과 거래내역은 계속 확인할 수 있어요. 다시 이용할 수 있게 되면 이 안내가 사라집니다.
        </p>
      </div>
    </div>
  )
}

/** 조회 실패 안내. 0원이나 빈 내역으로 오해하지 않도록 값 대신 보여 준다. */
export function LoadFailed({
  message = "잠시 불러오지 못했어요.",
  onRetry,
  className,
}: {
  message?: string
  onRetry: () => void
  className?: string
}) {
  return (
    <div
      className={cn("flex flex-col items-center gap-3 px-5 py-10 text-center text-sm text-muted-foreground", className)}
    >
      <p>{message}</p>
      <Button variant="outline" size="sm" onClick={onRetry}>
        다시 시도
      </Button>
    </div>
  )
}
