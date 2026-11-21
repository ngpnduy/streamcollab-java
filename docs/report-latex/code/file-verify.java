                    case FileFinishBody b -> {
                        checkControl(id, b.transferId(), message, FILE_FINISH);
                        if (t.sending || (t.state != ACCEPTED && t.state != TRANSFERRING) || t.progress != t.size) {
                            end(t, FAILED, FileFailure.Code.SIZE_MISMATCH, true);
                            return null;
                        }
                        t.state = VERIFYING;
                        publish(t);
                        try {
                            if (!hash(t.path).equals(t.hash)) { end(t, FAILED, FileFailure.Code.CHECKSUM_MISMATCH, true); return null; }
                        } catch (IOException error) {
                            end(t, FAILED, FileFailure.Code.IO_ERROR, true);
                            throw error;
                        }
                        end(t, COMPLETED, null, false);
                        complete = true;
                    }
