        var scheduler = state.getSendScheduler();
        boolean canStart = state.outstandingFragments() < remoteCredit;
        java.util.function.Predicate<SendScheduler.ScheduledSegment> eligible =
            item -> state.isManagement(item.message().streamId()) || canStart || item.message().isReserved(item.fragmentIndex());
        var next = scheduler.peekEligible(eligible);

        while (next != null
                && (next.message().isTerminal()
                    || next.message().isAcknowledged(
                        next.fragmentIndex()
                    ))) {
            scheduler.removeHead(next);
            next = scheduler.peekEligible(eligible);
        }
