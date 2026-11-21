                state.pumpReceived(peerId, events);
                state.getAckTracker().updateReceiverCredit(state.receiverCredit(events));
                if (!processSendResult()) {
                    if (accepting) failure = new ProtocolException(
                        ErrorCode.IO_ERROR, "UDP endpoint is closed.", false);
                    break; // expected I/O lifecycle failure, not an uncaught owner exception
                }

                state.onTimer(
                    System.nanoTime(),
                    state.getLossDetector().rtoNanos(),
                    MAX_RETRY_SCHEDULES
                );

                if (dispatcher != null) {
                    dispatcher.dispatchNext(outbound, dataBudget.getAsInt(), System.nanoTime());
                }
