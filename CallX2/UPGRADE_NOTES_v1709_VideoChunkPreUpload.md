# v1709 Chunked background video, pre-upload, network lanes
- Outbox/share videos upload in 5 MB chunks (same uploader as the chat screen).
- Share picker starts uploading up to 2 videos before Send: 2+ chats selected, unmetered network only.
  The video reaches Cloudinary even if the user then cancels. Turn off: ContactsActivity.PRE_UPLOAD_VIDEO.
- Unmetered network: 4 photo/file lanes and 3 video lanes (mobile data: 3 and 2).
- Resume after the app is killed is not done: the upload starts again.
- Not compiled or device tested.
