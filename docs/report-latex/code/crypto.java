        Cipher cipher = initCipher(Cipher.DECRYPT_MODE, receiveKey, receivePrefix, packetNumber);
        cipher.updateAAD(numberAndHeader(packetNumber, header));
        final byte[] plaintext;
        try {
            plaintext = cipher.doFinal(ciphertextAndTag);
        } catch (AEADBadTagException invalidTag) {
            throw new UdpSecurityException("AUTHENTICATION_FAILED");
        }
        if (!replay.accept(packetNumber)) {
            Arrays.fill(plaintext, (byte) 0);
            throw new UdpSecurityException("REPLAY_REJECTED");
        }
        return plaintext;
