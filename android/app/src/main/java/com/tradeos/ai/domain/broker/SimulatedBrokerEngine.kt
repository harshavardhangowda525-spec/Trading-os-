package com.tradeos.ai.domain.broker

import com.tradeos.ai.core.model.Candle
import com.tradeos.ai.core.model.FeeBreakdown
import com.tradeos.ai.core.model.HypotheticalAction
import com.tradeos.ai.core.model.OrderApprovalStatus
import com.tradeos.ai.core.model.PositionSide
import com.tradeos.ai.core.model.PositionStatus
import com.tradeos.ai.core.model.RiskCheckResult
import com.tradeos.ai.core.model.SimulatedOrder
import com.tradeos.ai.core.model.SimulatedOrderSide
import com.tradeos.ai.core.model.SimulatedOrderStatus
import com.tradeos.ai.core.model.SimulatedOrderType
import com.tradeos.ai.core.model.SimulatedPosition
import com.tradeos.ai.core.model.StrategySignal
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Independent Simulated Paper-Trading Brokerage Engine (Section 11).
 *
 * SAFETY & REALISM GUARANTEES:
 * 1. ZERO real-money order submission capability exists in this engine or application.
 * 2. Every order and position carries `isSimulated = true` enforced at runtime & SQLite CHECK level.
 * 3. Never fills at prices unavailable in the authorised market candle/quote.
 * 4. Models realistic NSE ETF slippage, volume-bounded partial fills, and full Zerodha/NSE transaction costs.
 * 5. Conservative Intra-Candle OCO Assumption: When a single completed candle's [low, high] spans BOTH
 *    the Stop-Loss and the Target price, the engine deterministically assumes the STOP-LOSS was hit first.
 */
object SimulatedBrokerEngine {

    private const val MAX_CANDLE_VOLUME_PARTICIPATION = 0.05 // Max 5% of bar volume for realistic fill liquidity
    private const val BASE_SLIPPAGE_BPS = 3.0                // 3 bps (0.03%) baseline ETF spread/impact slippage

    data class ExecutionFillOutcome(
        val order: SimulatedOrder,
        val openedPosition: SimulatedPosition?,
        val cashDeltaInr: Double
    )

    data class PositionUpdateOutcome(
        val updatedPosition: SimulatedPosition,
        val closed: Boolean,
        val cashReturnedInr: Double
    )

    /**
     * Realistic Indian NSE Intraday/Delivery ETF Brokerage & Statutory Cost Estimator (Zerodha Kite schedule).
     * - Intraday Brokerage: min(₹20, 0.03% of turnover) per executed leg
     * - STT: 0.025% on sell side (intraday)
     * - NSE Exchange Txn Charge: 0.00297% of turnover
     * - SEBI Turnover Fee: 0.0001% of turnover
     * - Stamp Duty: 0.003% on buy side
     * - GST: 18% on (Brokerage + Exchange Txn + SEBI Fee)
     */
    fun estimateLegFees(turnoverInr: Double, isBuyLeg: Boolean): FeeBreakdown {
        if (turnoverInr <= 0.0) return FeeBreakdown(0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val brokerage = min(20.0, turnoverInr * 0.0003)
        val stt = if (!isBuyLeg) turnoverInr * 0.00025 else 0.0
        val exchTxn = turnoverInr * 0.0000297
        val sebi = turnoverInr * 0.000001
        val stamp = if (isBuyLeg) turnoverInr * 0.00003 else 0.0
        val gst = (brokerage + exchTxn + sebi) * 0.18
        return FeeBreakdown(
            brokerageInr = roundPaise(brokerage),
            sttInr = roundPaise(stt),
            exchangeTxnChargeInr = roundPaise(exchTxn),
            sebiFeeInr = roundPaise(sebi),
            stampDutyInr = roundPaise(stamp),
            gstInr = roundPaise(gst)
        )
    }

    fun calculateSlippagePerShare(price: Double, side: SimulatedOrderSide, atrPct: Double = 0.35): Double {
        val volFactor = (atrPct / 0.35).coerceIn(0.8, 3.0)
        val raw = max(0.01, price * (BASE_SLIPPAGE_BPS / 10_000.0) * volFactor)
        return roundPaise(if (side == SimulatedOrderSide.BUY) raw else -raw)
    }

    /**
     * Stages an order in `PENDING_HUMAN_REVIEW` when human approval workflow practice is enabled,
     * or executes immediately against the current verified market candle when autonomous paper execution is active.
     */
    fun createOrExecuteEntryOrder(
        signal: StrategySignal,
        riskResult: RiskCheckResult,
        executionCandle: Candle,
        aiAssisted: Boolean,
        requireHumanApproval: Boolean,
        atrPct: Double = 0.35,
        nowMs: Long = System.currentTimeMillis()
    ): ExecutionFillOutcome {
        require(riskResult.approved && riskResult.approvedQuantity > 0) {
            "SimulatedBrokerEngine cannot create entry order without deterministic RiskEngine approval."
        }
        val side = if (signal.action == HypotheticalAction.BUY) SimulatedOrderSide.BUY else SimulatedOrderSide.SELL
        val orderId = "SIM-ORD-${executionCandle.closeTimeMs}-${signal.strategyId.id.take(4).uppercase()}"

        if (requireHumanApproval) {
            val staged = SimulatedOrder(
                orderId = orderId,
                correlationId = signal.correlationId,
                isSimulated = true,
                symbol = signal.symbol,
                exchange = signal.exchange,
                strategyId = signal.strategyId,
                side = side,
                orderType = signal.suggestedOrderType,
                approvalStatus = OrderApprovalStatus.PENDING_HUMAN_REVIEW,
                orderStatus = SimulatedOrderStatus.PENDING,
                requestedQty = riskResult.approvedQuantity,
                filledQty = 0,
                requestedPrice = signal.referenceEntryPrice,
                averageFillPrice = null,
                slippageInr = 0.0,
                estimatedFeesInr = 0.0,
                stopLossPrice = signal.stopLossPrice,
                targetPrice = signal.targetPrice,
                dataSource = signal.dataSource,
                createdAtMs = nowMs,
                updatedAtMs = nowMs
            )
            return ExecutionFillOutcome(staged, null, 0.0)
        }

        return fillOrderAgainstCandle(
            baseOrder = SimulatedOrder(
                orderId = orderId,
                correlationId = signal.correlationId,
                isSimulated = true,
                symbol = signal.symbol,
                exchange = signal.exchange,
                strategyId = signal.strategyId,
                side = side,
                orderType = signal.suggestedOrderType,
                approvalStatus = OrderApprovalStatus.AUTO_APPROVED_SIM,
                orderStatus = SimulatedOrderStatus.PENDING,
                requestedQty = riskResult.approvedQuantity,
                filledQty = 0,
                requestedPrice = signal.referenceEntryPrice,
                averageFillPrice = null,
                slippageInr = 0.0,
                estimatedFeesInr = 0.0,
                stopLossPrice = signal.stopLossPrice,
                targetPrice = signal.targetPrice,
                dataSource = signal.dataSource,
                createdAtMs = nowMs,
                updatedAtMs = nowMs
            ),
            candle = executionCandle,
            invalidationPrice = signal.invalidationPrice,
            aiAssisted = aiAssisted,
            atrPct = atrPct,
            nowMs = nowMs
        )
    }

    /**
     * Evaluates a PENDING order (autonomous or human-approved) against an actual market [Candle].
     * Never fills outside `[candle.low, candle.high]` and respects volume-bounded partial fills.
     */
    fun fillOrderAgainstCandle(
        baseOrder: SimulatedOrder,
        candle: Candle,
        invalidationPrice: Double,
        aiAssisted: Boolean,
        atrPct: Double = 0.35,
        nowMs: Long = System.currentTimeMillis()
    ): ExecutionFillOutcome {
        // Check limit reachability inside the candle's actual traded range
        if (baseOrder.orderType == SimulatedOrderType.LIMIT) {
            val reachable = if (baseOrder.side == SimulatedOrderSide.BUY) {
                candle.low <= baseOrder.requestedPrice
            } else {
                candle.high >= baseOrder.requestedPrice
            }
            if (!reachable) {
                return ExecutionFillOutcome(baseOrder.copy(updatedAtMs = nowMs), null, 0.0)
            }
        }

        // Volume-bounded partial fill support
        val maxLiqQty = if (candle.volume > 0L) {
            max(1L, (candle.volume * MAX_CANDLE_VOLUME_PARTICIPATION).toLong()).toInt()
        } else {
            baseOrder.requestedQty
        }
        val fillQty = min(baseOrder.requestedQty, maxLiqQty)
        if (fillQty <= 0) {
            return ExecutionFillOutcome(baseOrder.copy(updatedAtMs = nowMs), null, 0.0)
        }

        val refPrice = if (baseOrder.orderType == SimulatedOrderType.LIMIT) {
            baseOrder.requestedPrice.coerceIn(candle.low, candle.high)
        } else {
            candle.close
        }
        val signedSlip = calculateSlippagePerShare(refPrice, baseOrder.side, atrPct)
        // Clamp fill price strictly within the candle's observed [low, high] range so we NEVER invent unavailable prices!
        val fillPrice = roundPaise((refPrice + signedSlip).coerceIn(candle.low, candle.high))
        val totalSlipInr = roundPaise(kotlin.math.abs(fillPrice - refPrice) * fillQty)
        val entryFees = estimateLegFees(fillPrice * fillQty, isBuyLeg = baseOrder.side == SimulatedOrderSide.BUY).totalFeesInr

        val status = if (fillQty < baseOrder.requestedQty) {
            SimulatedOrderStatus.PARTIALLY_FILLED
        } else {
            SimulatedOrderStatus.FILLED
        }

        val filledOrder = baseOrder.copy(
            orderStatus = status,
            filledQty = fillQty,
            averageFillPrice = fillPrice,
            slippageInr = totalSlipInr,
            estimatedFeesInr = entryFees,
            updatedAtMs = nowMs
        )

        val posSide = if (baseOrder.side == SimulatedOrderSide.BUY) PositionSide.LONG else PositionSide.SHORT
        val position = SimulatedPosition(
            positionId = "SIM-POS-${candle.closeTimeMs}-${baseOrder.orderId.takeLast(4)}",
            entryOrderId = filledOrder.orderId,
            correlationId = filledOrder.correlationId,
            isSimulated = true,
            symbol = filledOrder.symbol,
            exchange = filledOrder.exchange,
            strategyId = filledOrder.strategyId,
            aiAssisted = aiAssisted,
            side = posSide,
            status = PositionStatus.OPEN,
            quantity = fillQty,
            entryPrice = fillPrice,
            currentLtp = candle.close,
            stopLossPrice = filledOrder.stopLossPrice,
            targetPrice = filledOrder.targetPrice,
            invalidationLevel = invalidationPrice,
            unrealisedPnlInr = 0.0,
            estimatedTotalFeesInr = entryFees,
            openedAtMs = nowMs
        )

        // Reserve notional capital + entry fees from virtual cash
        val cashOutflow = -((fillPrice * fillQty) + entryFees)
        return ExecutionFillOutcome(filledOrder, position, roundPaise(cashOutflow))
    }

    /**
     * Evaluates an OPEN simulated position against a new market candle (OCO Stop-Loss & Target).
     *
     * DOCUMENTED CONSERVATIVE TIE-BREAKER (Section 11):
     * When `candle.low` and `candle.high` breach BOTH `stopLossPrice` and `targetPrice` within the same
     * candle and intra-bar tick ordering is unknown, we deterministically fill at `stopLossPrice`
     * ("SIMULATED_OCO_STOP_LOSS_AMBIGUOUS_BAR_CONSERVATIVE") so performance metrics are never inflated.
     */
    fun evaluateOpenPositionOnCandle(
        position: SimulatedPosition,
        candle: Candle,
        forceSessionSquareOff: Boolean = false,
        atrPct: Double = 0.35
    ): PositionUpdateOutcome {
        if (position.status == PositionStatus.CLOSED) {
            return PositionUpdateOutcome(position, closed = false, cashReturnedInr = 0.0)
        }

        val isLong = position.side == PositionSide.LONG
        val slHit = if (isLong) candle.low <= position.stopLossPrice else candle.high >= position.stopLossPrice
        val tpHit = if (isLong) candle.high >= position.targetPrice else candle.low <= position.targetPrice

        var rawExitPrice: Double? = null
        var exitReason: String? = null

        when {
            slHit && tpHit -> {
                rawExitPrice = position.stopLossPrice
                exitReason = "SIMULATED_STOP_LOSS_CONSERVATIVE_TIEBREAK"
            }
            slHit -> {
                rawExitPrice = position.stopLossPrice
                exitReason = "SIMULATED_STOP_LOSS_HIT"
            }
            tpHit -> {
                rawExitPrice = position.targetPrice
                exitReason = "SIMULATED_TARGET_HIT"
            }
            forceSessionSquareOff -> {
                rawExitPrice = candle.close
                exitReason = "SIMULATED_EOD_SESSION_SQUAREOFF"
            }
        }

        if (rawExitPrice == null) {
            val markToMarketGross = if (isLong) {
                (candle.close - position.entryPrice) * position.quantity
            } else {
                (position.entryPrice - candle.close) * position.quantity
            }
            val updated = position.copy(
                currentLtp = candle.close,
                unrealisedPnlInr = roundPaise(markToMarketGross)
            )
            return PositionUpdateOutcome(updated, closed = false, cashReturnedInr = 0.0)
        }

        val exitOrderSide = if (isLong) SimulatedOrderSide.SELL else SimulatedOrderSide.BUY
        val exitSlip = if (exitReason!!.contains("TARGET")) 0.0 else calculateSlippagePerShare(rawExitPrice, exitOrderSide, atrPct)
        val clampedExit = roundPaise((rawExitPrice + exitSlip).coerceIn(candle.low, candle.high))

        val grossPnl = roundPaise(
            if (isLong) (clampedExit - position.entryPrice) * position.quantity
            else (position.entryPrice - clampedExit) * position.quantity
        )
        val exitFees = estimateLegFees(clampedExit * position.quantity, isBuyLeg = !isLong).totalFeesInr
        val totalFees = roundPaise(position.estimatedTotalFeesInr + exitFees)
        val netPnl = roundPaise(grossPnl - totalFees)

        // Return reserved entry principal + gross P&L minus exit leg fees (entry fees were already deducted at entry)
        val cashReturned = roundPaise((position.entryPrice * position.quantity) + grossPnl - exitFees)

        val closedPos = position.copy(
            status = PositionStatus.CLOSED,
            currentLtp = clampedExit,
            unrealisedPnlInr = 0.0,
            realisedGrossPnlInr = grossPnl,
            estimatedTotalFeesInr = totalFees,
            realisedNetPnlInr = netPnl,
            exitPrice = clampedExit,
            exitReason = exitReason,
            closedAtMs = candle.closeTimeMs
        )
        return PositionUpdateOutcome(closedPos, closed = true, cashReturnedInr = cashReturned)
    }

    private fun roundPaise(v: Double): Double = (v * 100.0).roundToInt() / 100.0
}
