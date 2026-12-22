/*
 * Jigasi, the JItsi GAteway to SIP.
 *
 * Copyright @ 2015 Atlassian Pty Ltd
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jitsi.jigasi;

import net.java.sip.communicator.service.protocol.*;
import net.java.sip.communicator.service.protocol.event.*;
import net.java.sip.communicator.service.protocol.mock.*;
import net.java.sip.communicator.service.protocol.mock.muc.*;
import org.jitsi.utils.logging.Logger;
import org.osgi.framework.*;

/**
 * Mock JVB focus used for unit tests purposes.
 *
 * @author Pawel Domas
 */
public class MockJvbConferenceFocus
    implements ChatRoomMemberPresenceListener,
               ServiceListener
{
    /**
     * The logger.
     */
    private final static Logger logger
        = Logger.getLogger(MockJvbConferenceFocus.class);

    private final String roomName;

    private MockCall xmppCall;

    private MockMultiUserChat chatRoom;

    private String myName;

    private MockRoomMember myMember;

    private boolean leaveRoomAfterInvite;

    /**
     * If set, the focus sends the invite from another thread, after the member has finished joining, and runs this
     * just before it.
     */
    private volatile Runnable beforeInvite;

    /**
     * Whether the last invite was answered: its call went in progress.
     */
    private volatile boolean inviteAnswered;

    /**
     * When set, the session-initiate is sent from this JID instead of the focus occupant JID of the room. Used by the
     * tests to exercise the reject path (an invite that does not come from the focus).
     */
    private String inviteFrom;

    public MockJvbConferenceFocus(String roomName)
    {
        this.roomName = roomName;

        // we now filter and do not allow invites from non focus user
        myName = "focus";
    }

    public void setup()
        throws OperationFailedException, OperationNotSupportedException
    {
        JigasiBundleActivator.osgiContext.addServiceListener(this);
    }

    @Override
    public void serviceChanged(ServiceEvent serviceEvent)
    {
        if (serviceEvent.getType() == ServiceEvent.REGISTERED)
        {
            ServiceReference<?> ref = serviceEvent.getServiceReference();

            Object service = JigasiBundleActivator.osgiContext.getService(ref);
            if (service instanceof ProtocolProviderService)
            {
                ProtocolProviderService protocol
                    = (ProtocolProviderService) service;

                if (ProtocolNames.JABBER.equals(protocol.getProtocolName()))
                {
                    try
                    {
                        logger.info(
                            myName + " registers for provider " + protocol);

                        setXmppProvider(protocol);
                    }
                    catch (OperationFailedException e)
                    {
                        logger.error(e, e);
                    }
                    catch (OperationNotSupportedException e)
                    {
                        logger.error(e, e);
                    }
                }
            }
            JigasiBundleActivator.osgiContext.removeServiceListener(this);
        }
    }

    public void tearDown()
    {
        JigasiBundleActivator.osgiContext.removeServiceListener(this);

        if (chatRoom != null)
        {
            chatRoom.removeMemberPresenceListener(this);

            chatRoom.mockLeave(myMember.getName());

            myMember = null;

            chatRoom = null;
        }
    }

    public Call getCall()
    {
        return xmppCall;
    }

    /**
     * Sets something to run just before the focus sends the invite. The invite is then sent from another thread,
     * after the member has finished joining.
     */
    public void setBeforeInvite(Runnable beforeInvite)
    {
        this.beforeInvite = beforeInvite;
    }

    /**
     * Returns whether the last invite was answered: its call went in progress.
     */
    public boolean isInviteAnswered()
    {
        return inviteAnswered;
    }

    public MockMultiUserChat getChatRoom()
    {
        return chatRoom;
    }

    private void inviteToConference(ChatRoomMember member)
    {
        Runnable beforeInvite = this.beforeInvite;
        if (beforeInvite == null)
        {
            sendInvite(member);
            return;
        }

        new Thread(() ->
        {
            try
            {
                // let the member finish joining the room
                Thread.sleep(500);
            }
            catch (InterruptedException e)
            {
                Thread.currentThread().interrupt();
                return;
            }

            beforeInvite.run();
            sendInvite(member);
        }).start();
    }

    private void sendInvite(ChatRoomMember member)
    {
        MockBasicTeleOpSet xmppTele
            = (MockBasicTeleOpSet) member.getProtocolProvider()
                    .getOperationSet(OperationSetBasicTelephony.class);

        // Mimic the focus sending the session-initiate from its occupant JID in the room (<room JID>/<focus>).
        String from = inviteFrom != null ? inviteFrom : roomName + "/" + myName;
        inviteAnswered = false;
        xmppCall
            = xmppTele.createIncomingCall(from);
        xmppCall.addCallChangeListener(new CallChangeAdapter()
        {
            @Override
            public void callStateChanged(CallChangeEvent evt)
            {
                if (CallState.CALL_IN_PROGRESS.equals(evt.getNewValue()))
                {
                    inviteAnswered = true;
                }
            }
        });
        // The invite is answered on other threads, so this can happen before the listener is added.
        if (CallState.CALL_IN_PROGRESS.equals(xmppCall.getCallState()))
        {
            inviteAnswered = true;
        }

        logger.info(
            myName + " is inviting " + member.getName()
                + " to join conference in room " + roomName);

        if (leaveRoomAfterInvite)
        {
            logger.info(myName + " invited peer will leave the room");

            // let's leave after the xmpp call is in progress, as ended and connected will race for the call
            new Thread(new Runnable()
            {
                @Override
                public void run()
                {
                    try
                    {
                        logger.info("waiting for in progress on " + xmppCall);
                        CallStateListener callStateWatch = new CallStateListener();
                        callStateWatch.waitForState(
                            xmppCall, CallState.CALL_IN_PROGRESS, CallsHandlingTest.STATE_TIMEOUT);
                        logger.info("done waiting for in progress on " + xmppCall);
                    }
                    catch (InterruptedException e)
                    {
                        throw new RuntimeException(e);
                    }

                    logger.info(myName + " leaving the room");
                    tearDown();
                }
            }).start();
        }
    }

    @Override
    public void memberPresenceChanged(ChatRoomMemberPresenceChangeEvent evt)
    {
        if (ChatRoomMemberPresenceChangeEvent.MEMBER_JOINED
            .equals(evt.getEventType()))
        {
            // Establish call session with new participant
            inviteToConference(evt.getChatRoomMember());
        }
    }

    private void setXmppProvider(ProtocolProviderService xmppProvider)
        throws OperationFailedException, OperationNotSupportedException
    {
        MockMultiUserChatOpSet xmppMucOpSet
            = (MockMultiUserChatOpSet) xmppProvider
                .getOperationSet(OperationSetMultiUserChat.class);

        this.chatRoom
            = (MockMultiUserChat) xmppMucOpSet.findRoom(roomName);

        if (chatRoom == null)
        {
            chatRoom = (MockMultiUserChat) xmppMucOpSet
                .createChatRoom(roomName, null);
        }

        logger.info(myName + " created room " + roomName);

        this.myMember = chatRoom.mockOwnerJoin(myName);

        if (chatRoom.getMembersCount() > 0)
        {
            // Invite immediately all people in the room
            for (ChatRoomMember member : chatRoom.getMembers())
            {
                if (member != myMember)
                {
                    inviteToConference(member);
                }
            }
        }
        // Listen for any new participants
        chatRoom.addMemberPresenceListener(this);
    }

    public String getRoomName()
    {
        return roomName;
    }

    public void setLeaveRoomAfterInvite(boolean leaveRoomAfterInvite)
    {
        this.leaveRoomAfterInvite = leaveRoomAfterInvite;
    }

    public void setInviteFrom(String inviteFrom)
    {
        this.inviteFrom = inviteFrom;
    }
}
