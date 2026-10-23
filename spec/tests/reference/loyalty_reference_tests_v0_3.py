#!/usr/bin/env python3
"""Executable *model-level* vectors, not PostgreSQL integration tests.

Scope is deliberately narrow: Points FEFO/expiry, debt causality and restoration,
concurrency/idempotency in a serialized reference model; basic Stamp thresholds.
Not a production reference reducer for arbitrary interleaved reversals.
"""
from __future__ import annotations
from concurrent.futures import ThreadPoolExecutor
from dataclasses import dataclass, field
from threading import Barrier, Lock
import unittest


@dataclass
class Lot:
    id: str
    nominal: int
    expires: int
    remaining: int
    revoked: bool = False
    expired_amount: int = 0
    canceled_expired_spend: int = 0


@dataclass
class Offset:
    lot_id: str
    qty: int


@dataclass
class Debt:
    source_spend: str
    source_lot: str
    unpaid: int
    offsets: list[Offset] = field(default_factory=list)
    released: bool = False


class PointsReference:
    def __init__(self):
        self.lock = Lock()
        self.now = 0
        self.balance = 0
        self.lots: dict[str, Lot] = {}
        self.spends: dict[str, list[tuple[str, int]]] = {}
        self.canceled_spends: set[str] = set()
        self.canceled_earns: set[str] = set()
        self.debts: list[Debt] = []
        self.requests = {}
        self.events = []

    def audit(self, event_type, qty, lot_id=None, related=None):
        self.events.append((event_type, qty, lot_id, related))

    def reconcile(self):
        liquid = sum(l.remaining for l in self.lots.values()
                     if not l.revoked and l.expires > self.now)
        assert liquid == max(self.balance, 0), (liquid, self.balance)
        assert all(0 <= l.remaining <= l.nominal for l in self.lots.values())

    def expiry(self):
        for l in self.lots.values():
            if not l.revoked and l.expires <= self.now and l.remaining:
                self.balance -= l.remaining
                self.audit('POINTS_EXPIRE', -l.remaining, l.id)
                l.expired_amount += l.remaining
                l.remaining = 0
        self.reconcile()

    def _settle_debt_from(self, lot: Lot):
        for d in self.debts:
            if not d.released and d.unpaid and lot.remaining:
                q = min(d.unpaid, lot.remaining)
                lot.remaining -= q
                d.unpaid -= q
                d.offsets.append(Offset(lot.id, q))
                self.audit('POINTS_DEBT_OFFSET', q, lot.id, d.source_spend)

    def earn(self, lot_id, qty, expiry):
        assert qty > 0 and lot_id not in self.lots and expiry > self.now
        self.expiry()
        lot = Lot(lot_id, qty, expiry, qty)
        self.lots[lot_id] = lot
        self.balance += qty
        self.audit('POINTS_EARN', qty, lot.id)
        self._settle_debt_from(lot)
        self.reconcile()

    def spend(self, spend_id, qty):
        self.expiry()
        assert spend_id not in self.spends and qty > 0
        if self.balance < qty:
            raise ValueError('INSUFFICIENT_POINTS')
        remaining = qty
        allocations = []
        for l in sorted(self.lots.values(), key=lambda a: (a.expires, a.id)):
            if l.revoked or l.expires <= self.now: continue
            q = min(remaining, l.remaining)
            if q:
                l.remaining -= q
                allocations.append((l.id, q))
                self.balance -= q
                self.audit('POINTS_SPEND', -q, l.id, spend_id)
                remaining -= q
            if remaining == 0: break
        assert remaining == 0
        self.spends[spend_id] = allocations
        self.reconcile()
        return tuple(allocations)

    def submit_spend(self, key, payload, spend_id, qty):
        with self.lock:
            if key in self.requests:
                old_payload, response = self.requests[key]
                if payload != old_payload:
                    raise ValueError('IDEMPOTENCY_CONFLICT')
                return response
            response = self.spend(spend_id, qty)
            self.requests[key] = (payload, response)
            return response

    def cancel_earn(self, lot_id):
        self.expiry()
        assert lot_id in self.lots and lot_id not in self.canceled_earns
        lot = self.lots[lot_id]
        assert not lot.revoked
        # Already expired rights must NOT be debited again.
        effective_debit = lot.nominal - lot.expired_amount - lot.canceled_expired_spend
        if effective_debit < 0: raise AssertionError('bad causal debit')
        consumed = [(sid, qty) for sid, allocs in self.spends.items()
                    if sid not in self.canceled_spends for lid, qty in allocs if lid == lot_id]
        self.balance -= effective_debit
        self.audit('POINTS_EARN_REVERSE', -effective_debit, lot_id)
        lot.remaining = 0
        lot.revoked = True
        for sid, qty in consumed:
            debt = Debt(sid, lot_id, qty)
            self.debts.append(debt)
            self.audit('POINTS_DEBT_CREATE', qty, lot_id, sid)
            for other in sorted(self.lots.values(), key=lambda x: (x.expires, x.id)):
                if not other.revoked and other.id != lot_id and other.expires > self.now:
                    self._settle_debt_from(other)
        self.canceled_earns.add(lot_id)
        self.reconcile()

    def cancel_spend(self, spend_id):
        self.expiry()
        assert spend_id in self.spends and spend_id not in self.canceled_spends
        for lid, amount in self.spends[spend_id]:
            l = self.lots[lid]
            if not l.revoked:
                if l.expires > self.now:
                    l.remaining += amount
                    self.balance += amount
                    self.audit('POINTS_RESTORE', amount, lid, spend_id)
                else:
                    l.canceled_expired_spend += amount
                    self.audit('POINTS_RESTORE_EXPIRED', 0, lid, spend_id)
                continue
            for debt in [d for d in self.debts if d.source_spend == spend_id
                         and d.source_lot == lid and not d.released]:
                if debt.unpaid:
                    self.balance += debt.unpaid
                    self.audit('POINTS_DEBT_RELEASE', debt.unpaid, None, spend_id)
                for off in debt.offsets:
                    source = self.lots[off.lot_id]
                    if not source.revoked and source.expires > self.now:
                        source.remaining += off.qty
                        self.balance += off.qty
                        self.audit('POINTS_DEBT_RELEASE', off.qty, source.id, spend_id)
                    else:
                        self.audit('POINTS_DEBT_RELEASE_EXPIRED', 0, source.id, spend_id)
                debt.released = True
        self.canceled_spends.add(spend_id)
        self.reconcile()


class StampReference:
    def __init__(self, threshold):
        self.published_threshold = threshold
        self.current_threshold = threshold
        self.progress = 0
        self.next_reward = 1
        self.rewards = {}
        self.historical_thresholds = []

    def change_threshold(self, threshold):
        assert threshold > 0
        self.published_threshold = threshold

    def buy(self, paid_coffee):
        assert paid_coffee >= 0
        awards = []
        for _ in range(paid_coffee):
            self.progress += 1
            if self.progress == self.current_threshold:
                rid = f'r{self.next_reward}'
                self.next_reward += 1
                self.rewards[rid] = 'AVAILABLE'
                self.historical_thresholds.append(self.current_threshold)
                awards.append(rid)
                self.progress = 0
                self.current_threshold = self.published_threshold
        return awards

    def redeem(self, reward):
        assert self.rewards[reward] == 'AVAILABLE'
        self.rewards[reward] = 'REDEEMED'


class LoyaltyVectors(unittest.TestCase):
    def test_parallel_spend_single_winner(self):
        m = PointsReference();m.earn('X', 100, 100)
        barrier = Barrier(2)
        def call(n):
            barrier.wait()
            try: return m.submit_spend('k'+str(n), ('pay',80), 's'+str(n),80)
            except ValueError as e: return str(e)
        with ThreadPoolExecutor(max_workers=2) as ex:
            out=list(ex.map(call,[1,2]))
        self.assertEqual(sum(isinstance(x,tuple) for x in out),1)
        self.assertEqual(m.balance,20)

    def test_idempotency_and_conflict(self):
        m=PointsReference();m.earn('X',100,100)
        a=m.submit_spend('key', ('pay',80),'s1',80)
        b=m.submit_spend('key', ('pay',80),'s1',80)
        self.assertEqual(a,b)
        self.assertEqual(sum(x[0]=='POINTS_SPEND' for x in m.events),1)
        with self.assertRaisesRegex(ValueError,'IDEMPOTENCY_CONFLICT'):
            m.submit_spend('key', ('pay',90),'s2',90)

    def test_fefo(self):
        m=PointsReference();m.earn('later',100,30);m.earn('earlier',40,20)
        self.assertEqual(m.spend('s1',50),(('earlier',40),('later',10)))

    def test_expiry_blocks_spend(self):
        m=PointsReference();m.earn('X',100,10);m.now=10
        with self.assertRaisesRegex(ValueError,'INSUFFICIENT_POINTS'):
            m.spend('s1',1)
        self.assertEqual(m.balance,0)

    def test_earn_reversal_creates_debt(self):
        m=PointsReference();m.earn('X',100,20);m.spend('s1',80)
        m.cancel_earn('X')
        self.assertEqual(m.balance,-80)
        self.assertEqual(m.lots['X'].remaining,0)

    def test_later_earn_covers_debt_and_reversing_spend_before_expiry(self):
        m=PointsReference();m.earn('X',100,20);m.spend('s1',80)
        m.cancel_earn('X');m.earn('Y',100,30)
        self.assertEqual((m.balance,m.lots['Y'].remaining),(20,20))
        m.cancel_spend('s1')
        self.assertEqual((m.balance,m.lots['Y'].remaining),(100,100))

    def test_expired_debt_funding_must_not_resurrect_points(self):
        m=PointsReference();m.earn('X',100,20);m.spend('s1',80)
        m.cancel_earn('X');m.earn('Y',100,30)
        m.now=31;m.expiry()
        m.cancel_spend('s1')
        self.assertEqual(m.balance,0)
        self.assertEqual(m.lots['Y'].remaining,0)
        self.assertTrue(any(e[0]=='POINTS_DEBT_RELEASE_EXPIRED' for e in m.events))

    def test_cancel_earn_after_expiry_no_double_debit(self):
        m=PointsReference();m.earn('X',100,10);m.spend('s1',80)
        m.now=11;m.expiry()  # 20 expires, 80 was already consumed
        m.cancel_earn('X')
        self.assertEqual(m.balance,-80)  # not -100

    def test_stamp_old_threshold_then_new(self):
        s=StampReference(5);s.buy(4);s.change_threshold(7)
        self.assertEqual(s.buy(3),['r1'])
        self.assertEqual(s.current_threshold,7)
        self.assertEqual(s.progress,2)
        self.assertEqual(s.historical_thresholds,[5])

    def test_stamp_multiple_rewards(self):
        s=StampReference(5)
        self.assertEqual(s.buy(13),['r1','r2'])
        self.assertEqual(s.progress,3)
        s.redeem('r1')
        with self.assertRaises(AssertionError):s.redeem('r1')
        self.assertEqual(s.rewards['r1'],'REDEEMED')


if __name__=='__main__':
    unittest.main(verbosity=2)
