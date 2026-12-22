"use client"

import type React from "react"
import { useState, useEffect, useMemo } from "react"
import Link from "next/link"
import { useRouter } from "next/navigation"
import { Wallet, ArrowLeftRight, Send, Plus, Landmark, RefreshCw } from "lucide-react"
import { AppShell } from "@/components/app/app-shell"
import { Card } from "@/components/ui/card"
import { Button } from "@/components/ui/button"
import { Progress } from "@/components/ui/progress"
import {
  Dialog,
  DialogContent,
  DialogHeader,
  DialogTitle,
  DialogDescription,
  DialogFooter,
} from "@/components/ui/dialog"
import { LoadFailed } from "@/components/app/service-notice"
import { TransactionRow } from "@/components/app/transaction-row"
import { RateChart, type RateChartPoint } from "@/components/app/rate-chart"
import { useStore, type Transaction, type TxStatus } from "@/lib/store"
import { formatKRW, CURRENCY_META, type CurrencyCode } from "@/lib/fx-data"
import {
  apiRequest,
  getLatestRate,
  getFxRateHistory,
  getTransactionHistory,
  type FxRateLatest,
  type FxRateHistory,
  type FxRateHistoryPeriod,
  type TransactionHistoryItem,
} from "@/lib/api"
import { formatFetchedAt } from "@/lib/utils"

const PERIODS: { key: FxRateHistoryPeriod; label: string }[] = [
  { key: "1D", label: "1일" },
  { key: "1W", label: "1주일" },
  { key: "1M", label: "1달" },
]

function formatRate(rate: number) {
  return `₩${Number(rate).toLocaleString("ko-KR", { minimumFractionDigits: 2, maximumFractionDigits: 2 })}`
}

// 기간별 X축 라벨 포맷 — 1D: HH:mm / 1W: M/D HH:00(시간 버킷) / 1M: M/D(일 버킷)
function formatHistoryLabel(iso: string, period: FxRateHistoryPeriod): string {
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  if (period === "1D") {
    return d.toLocaleTimeString("ko-KR", { hour: "2-digit", minute: "2-digit" })
  }
  if (period === "1W") {
    const h = String(d.getHours()).padStart(2, "0")
    return `${d.getMonth() + 1}/${d.getDate()} ${h}:00`
  }
  return `${d.getMonth() + 1}/${d.getDate()}`
}

function mapRemittanceStatus(status: string): TxStatus {
  if (status === "PENDING" || status === "FUNDED" || status === "PROCESSING" || status === "MANUAL_REVIEW") return "processing"
  if (status === "FAILED" || status === "REFUND_FAILED") return "failed"
  if (status === "CANCELED") return "canceled"
  if (status === "REFUNDED") return "refunded"
  return "completed"
}

function mapTransactionHistoryItem(tx: TransactionHistoryItem): Transaction | null {
  const isCredit = tx.direction === "CREDIT"
  const signedAmount = (amount: number) => Number(amount || 0) * (isCredit ? 1 : -1)
  const id = `${tx.transactionType}-${tx.journalId}-${tx.direction}-${tx.currency}`

  if (tx.transactionType === "CHARGE") {
    return {
      id,
      journalId: tx.journalId,
      type: "deposit",
      title: "KRW 입금",
      amountKRW: signedAmount(tx.amount),
      toCurrency: tx.currency as CurrencyCode,
      status: "completed",
      createdAt: tx.createdAt,
      detail: "모의계좌 입금",
    }
  }

  if (tx.transactionType === "WITHDRAW") {
    return {
      id,
      journalId: tx.journalId,
      type: "withdraw",
      title: "KRW 출금",
      amountKRW: signedAmount(tx.amount),
      toCurrency: tx.currency as CurrencyCode,
      status: "completed",
      createdAt: tx.createdAt,
      detail: "모의계좌 출금",
    }
  }

  if (tx.transactionType === "EXCHANGE") {
    return {
      id,
      journalId: tx.journalId,
      type: "exchange",
      title: `${tx.fromCurrency} → ${tx.toCurrency} 환전`,
      amountKRW: isCredit ? Number(tx.toAmount || 0) : -Number(tx.fromAmount || 0),
      fromCurrency: tx.fromCurrency as CurrencyCode,
      toCurrency: tx.toCurrency as CurrencyCode,
      rate: Number(tx.exchangeRate),
      fee: Number(tx.feeAmount),
      status: "completed",
      createdAt: tx.createdAt,
      fromAmount: Number(tx.fromAmount),
      toAmount: Number(tx.toAmount),
    }
  }

  if (tx.transactionType === "P2P_TRANSFER") {
    return {
      id,
      journalId: tx.journalId,
      type: "transfer",
      title: `이체 (${isCredit ? "받음" : "보냄"})`,
      amountKRW: signedAmount(tx.amount),
      toCurrency: tx.currency as CurrencyCode,
      status: "completed",
      createdAt: tx.createdAt,
      detail: tx.counterpartyEmail ? `${isCredit ? "보낸이" : "받는이"}: ${tx.counterpartyEmail}` : tx.memo,
    }
  }

  if (tx.transactionType === "REMITTANCE") {
    return {
      id,
      journalId: tx.journalId,
      type: "remittance",
      title: `해외송금 · ${tx.recipientName}`,
      amountKRW: signedAmount(tx.amount),
      toCurrency: tx.currency as CurrencyCode,
      status: mapRemittanceStatus(tx.status),
      createdAt: tx.createdAt,
      detail: `${tx.recipientBankName} · ${tx.recipientName} · ${tx.receiveAmount} ${tx.receiveCurrency}`,
    }
  }

  console.warn("Unsupported transaction type in dashboard recent transactions:", tx)
  return null
}

export default function DashboardPage() {
  const { user } = useStore()
  const [krwBalance, setKrwBalance] = useState<number | null>(null) // null = 불러오지 못함
  const [transactions, setTransactions] = useState<Transaction[] | null>(null) // null = 불러오지 못함
  const [annualLimit, setAnnualLimit] = useState<{ usedUsd: number; limitUsd: number } | null>(null) // null = 불러오지 못함
  const [reloadKey, setReloadKey] = useState(0)
  const [loading, setLoading] = useState(true)
  // null = 확인 중, true = 연결됨, false = 미연결
  const [accountLinked, setAccountLinked] = useState<boolean | null>(null)
  const [rate, setRate] = useState<FxRateLatest | null>(null)
  const [showKycPrompt, setShowKycPrompt] = useState(false)
  const router = useRouter()
  const [period, setPeriod] = useState<FxRateHistoryPeriod>("1D")
  const [history, setHistory] = useState<FxRateHistory | null>(null)
  const [historyLoading, setHistoryLoading] = useState(true)

  function handleQuickActionClick(e: React.MouseEvent) {
    if (accountLinked === false) {
      e.preventDefault()
      setShowKycPrompt(true)
    }
  }

  useEffect(() => {
    async function loadDashboardData() {
      setLoading(true)
      try {
        const [rateResult, accountResult, walletResult, transactionsResult, limitResult] = await Promise.allSettled([
          getLatestRate("USD", "KRW"),
          apiRequest("GET", "/api/v1/users/me/mock-account"),
          apiRequest<{ walletResponseList: { currency: string; balance: number }[] }>("GET", "/api/v1/wallets"),
          getTransactionHistory({ page: 0, size: 5 }),
          apiRequest<{ annualLimitUsd: number; usedUsd: number }>("GET", "/api/v1/transfers/limit"),
        ])

        if (rateResult.status === "fulfilled") {
          setRate(rateResult.value)
        } else {
          console.error("Failed to load latest rate:", rateResult.reason)
        }

        // 404만 "미연결"이다. 그 밖의 실패는 연결 여부를 알 수 없으므로 이전 상태를 유지한다.
        if (accountResult.status === "fulfilled") {
          setAccountLinked(true)
        } else if (accountResult.reason?.status === 404) {
          setAccountLinked(false)
        } else {
          console.error("Failed to load mock account:", accountResult.reason)
        }

        if (walletResult.status === "fulfilled") {
          const krw = walletResult.value.walletResponseList?.find((w) => w.currency === "KRW")?.balance || 0
          setKrwBalance(krw)
        } else {
          console.error("Failed to load wallet data:", walletResult.reason)
        }

        if (transactionsResult.status === "fulfilled") {
          const mapped = (transactionsResult.value.data || [])
            .filter(Boolean)
            .map(mapTransactionHistoryItem)
            .filter((tx): tx is Transaction => tx !== null)
          setTransactions(mapped)
        } else {
          console.error("Failed to load recent transactions:", transactionsResult.reason)
        }

        if (limitResult.status === "fulfilled") {
          setAnnualLimit({
            usedUsd: limitResult.value.usedUsd || 0,
            limitUsd: limitResult.value.annualLimitUsd || 100000,
          })
        } else {
          console.error("Failed to load remittance limit:", limitResult.reason)
        }
      } catch (err) {
        console.error("Failed to load dashboard data:", err)
      } finally {
        setLoading(false)
      }
    }
    loadDashboardData()
  }, [reloadKey])

  // 기간 변경 시 환율 이력 조회 — 늦게 도착한 이전 기간 응답이 최신 선택을 덮어쓰지 않도록 stale-guard
  useEffect(() => {
    let active = true
    setHistoryLoading(true)
    const load = async () => {
      try {
        const data = await getFxRateHistory("USD", "KRW", period)
        if (!active) return
        setHistory(data)
      } catch {
        if (active) setHistory(null)
      } finally {
        if (active) setHistoryLoading(false)
      }
    }
    load()
    return () => {
      active = false
    }
  }, [period])

  const pct = annualLimit ? Math.min(100, (annualLimit.usedUsd / annualLimit.limitUsd) * 100) : 0
  const reload = () => setReloadKey((key) => key + 1)
  const periodLabel = PERIODS.find((p) => p.key === period)?.label ?? ""

  // 이력 응답을 차트 포인트로 가공 (응답에 실린 history.period 기준으로 라벨 포맷)
  const chartData = useMemo<RateChartPoint[]>(() => {
    if (!history) return []
    return history.points.map((p) => ({ label: formatHistoryLabel(p.timestamp, history.period), rate: p.midRate }))
  }, [history])

  return (
    <AppShell title="대시보드">
      <div className="flex flex-col gap-6">
        <div>
          <h2 className="text-2xl font-bold tracking-tight">안녕하세요, {user?.name ?? "사용자"}님</h2>
          <p className="mt-1 text-sm text-muted-foreground">오늘의 자산 현황과 환율을 확인하세요.</p>
        </div>

        {/* Account not linked banner */}
        {accountLinked === false && (
          <Card className="flex flex-row items-center justify-between gap-4 border-2 border-primary/40 bg-primary/5 p-5">
            <div className="flex items-center gap-3">
              <span className="flex size-10 items-center justify-center rounded-full bg-primary/10 text-primary">
                <Landmark className="size-5" />
              </span>
              <div>
                <p className="font-semibold">연결된 계좌가 없어요</p>
                <p className="text-sm text-muted-foreground">
                  모의계좌를 연결하면 입출금, 환전, 해외송금을 이용할 수 있습니다.
                </p>
              </div>
            </div>
            <Button render={<Link href="/onboarding/link-account" />} size="sm">
              계좌 연결하기
            </Button>
          </Card>
        )}

        {/* Quick actions */}
        <div className="grid gap-3 sm:grid-cols-3">
          <Button
            render={<Link href="/wallet" onClick={handleQuickActionClick} />}
            size="lg"
            className="h-auto justify-start gap-3 rounded-2xl py-4"
          >
            <Plus className="size-5" /> 충전하기
          </Button>
          <Button
            render={<Link href="/exchange" onClick={handleQuickActionClick} />}
            size="lg"
            variant="outline"
            className="h-auto justify-start gap-3 rounded-2xl py-4"
          >
            <ArrowLeftRight className="size-5" /> 환전하기
          </Button>
          <Button
            render={<Link href="/remittance" onClick={handleQuickActionClick} />}
            size="lg"
            variant="outline"
            className="h-auto justify-start gap-3 rounded-2xl py-4"
          >
            <Send className="size-5" /> 해외송금
          </Button>
        </div>

        <Dialog open={showKycPrompt} onOpenChange={setShowKycPrompt}>
          <DialogContent>
            <DialogHeader>
              <DialogTitle>KYC 인증이 필요합니다</DialogTitle>
              <DialogDescription>
                이 서비스를 이용하려면 계좌 연결(KYC 인증)이 필요합니다. 지금 인증하시겠습니까?
              </DialogDescription>
            </DialogHeader>
            <DialogFooter>
              <Button variant="outline" onClick={() => setShowKycPrompt(false)}>
                아니요
              </Button>
              <Button onClick={() => router.push("/onboarding/link-account")}>예</Button>
            </DialogFooter>
          </DialogContent>
        </Dialog>

        <div className="grid gap-4 lg:grid-cols-3">
          {/* Wallet balance */}
          <Card className="gap-2 bg-primary p-6 text-primary-foreground">
            <span className="flex items-center gap-2 text-sm font-medium opacity-90">
              <Wallet className="size-4" /> KRW 지갑
            </span>
            <p className="mt-2 text-3xl font-bold tabular-nums">
              {krwBalance !== null ? formatKRW(krwBalance) : loading ? "로딩 중..." : "—"}
            </p>
            {!loading && krwBalance === null && (
              <button type="button" onClick={reload} className="self-start text-sm underline underline-offset-4">
                잠시 불러오지 못했어요. 다시 시도
              </button>
            )}
            <Link href="/wallet" className="mt-1 text-sm font-medium underline-offset-4 hover:underline">
              지갑 관리 →
            </Link>
          </Card>

          {/* Today rate */}
          <Card className="gap-2 p-6">
            <span className="flex items-center gap-1.5 text-sm font-medium text-muted-foreground">
              <span className="text-base" aria-hidden>
                {CURRENCY_META.USD.flag}
              </span>
              오늘의 환율 · USD/KRW
            </span>
            <p className="mt-2 text-3xl font-bold tabular-nums">
              {rate ? formatRate(rate.midRate) : loading ? "로딩 중..." : "-"}
            </p>
            {rate && <p className="text-sm text-muted-foreground">{formatFetchedAt(rate.fetchedAt)} 기준</p>}
          </Card>

          {/* Annual limit */}
          <Card className="gap-2 p-6">
            <span className="text-sm font-medium text-muted-foreground">연간 해외송금 한도</span>
            <p className="mt-2 text-2xl font-bold tabular-nums">
              {annualLimit ? `$${annualLimit.usedUsd.toLocaleString()}` : loading ? "..." : "—"}{" "}
              {annualLimit && (
                <span className="text-base font-normal text-muted-foreground">
                  / ${annualLimit.limitUsd.toLocaleString()}
                </span>
              )}
            </p>
            <Progress value={pct} className="mt-2 h-2" />
            {annualLimit || loading ? (
              <p className="text-xs text-muted-foreground">
                잔여 한도 {annualLimit ? `$${(annualLimit.limitUsd - annualLimit.usedUsd).toLocaleString()}` : "..."}
              </p>
            ) : (
              <button
                type="button"
                onClick={reload}
                className="self-start text-xs text-muted-foreground underline underline-offset-4"
              >
                잠시 불러오지 못했어요. 다시 시도
              </button>
            )}
          </Card>
        </div>

        {/* 환율 추이 차트 */}
        <Card className="p-5">
          <div className="flex flex-wrap items-center justify-between gap-3">
            <div>
              <h2 className="text-lg font-bold">USD/KRW 추이</h2>
              <p className="text-sm text-muted-foreground">최근 {periodLabel}</p>
            </div>
            {/* 기간 선택 토글 */}
            <div className="inline-flex gap-1 rounded-lg bg-secondary/60 p-1">
              {PERIODS.map((p) => (
                <button
                  key={p.key}
                  type="button"
                  onClick={() => setPeriod(p.key)}
                  className={`rounded-md px-3 py-1 text-sm font-medium transition-colors ${
                    period === p.key
                      ? "bg-background text-foreground shadow-sm"
                      : "text-muted-foreground hover:text-foreground"
                  }`}
                >
                  {p.label}
                </button>
              ))}
            </div>
          </div>
          <div className="mt-4 h-72 w-full">
            {historyLoading ? (
              <div className="flex h-full items-center justify-center gap-2 text-sm text-muted-foreground">
                <RefreshCw className="size-4 animate-spin" /> 추이를 불러오는 중...
              </div>
            ) : (
              <RateChart data={chartData} />
            )}
          </div>
          <div className="mt-4 flex flex-wrap gap-2">
            <Button render={<Link href="/exchange" />} className="flex-1 sm:flex-none">
              환전하기
            </Button>
            <Button render={<Link href="/reservations" />} variant="outline" className="flex-1 sm:flex-none">
              목표 환율 예약
            </Button>
          </div>
        </Card>

        {/* Recent transactions */}
        <Card className="p-5">
          <div className="mb-2 flex items-center justify-between">
            <h3 className="text-lg font-semibold">최근 거래</h3>
            <Link href="/transactions" className="text-sm font-medium text-primary hover:underline">
              전체보기
            </Link>
          </div>
          <div className="flex flex-col">
            {loading && !transactions ? (
              <div className="py-6 text-center text-sm text-muted-foreground">최근 거래를 불러오는 중입니다...</div>
            ) : !transactions ? (
              <LoadFailed message="최근 거래를 잠시 불러오지 못했어요." onRetry={reload} className="py-6" />
            ) : transactions.length === 0 ? (
              <div className="py-6 text-center text-sm text-muted-foreground">최근 거래 내역이 없습니다.</div>
            ) : (
              transactions.map((tx) => (
                <TransactionRow key={tx.id} tx={tx} />
              ))
            )}
          </div>
        </Card>
      </div>
    </AppShell>
  )
}
