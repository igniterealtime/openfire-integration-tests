-- Description: FMUC (XEP-0289, federated MUC) between room muc2 on the first server and room muc4 on the second
-- The same script is applied to both servers: muc2 exists only on the first and muc4 only on the second, so each UPDATE
-- changes a row on one server only. The values are those that the admin console's Federation page of a room stores.
-- Rooms muc1 and muc3 are not federated, so that tests can show that nothing crosses between them.

-- FMUC is off by default, for the whole server.
INSERT INTO ofProperty (name, propValue)
VALUES ('xmpp.muc.room.fmuc.enabled', 'true')
    ON CONFLICT (name) DO UPDATE SET propValue = 'true';

-- First server: muc2 joins muc4 on the second server (its outbound node), in master-master mode (0).
UPDATE ofMucRoom
   SET fmucEnabled = 1, fmucOutboundNode = 'muc4@conference.xmpp2.localhost.example', fmucOutboundMode = 0, fmucInboundNodes = NULL
 WHERE name = 'muc2';

-- Second server: muc4 accepts federation, and has no outbound node of its own.
UPDATE ofMucRoom
   SET fmucEnabled = 1, fmucOutboundNode = NULL, fmucOutboundMode = 0, fmucInboundNodes = NULL
 WHERE name = 'muc4';
