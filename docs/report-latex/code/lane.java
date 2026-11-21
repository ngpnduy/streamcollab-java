                scheduled.set(false);
                // Re-check: a submit may have enqueued after poll() returned null but before the flag reset.
                if (queue.isEmpty() || !scheduled.compareAndSet(false, true)) {
                    return;
                }
