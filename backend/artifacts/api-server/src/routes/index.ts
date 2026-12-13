import { Router } from 'express';
import healthRouter from './health';
import voiceRouter from './voice';
import paymentRouter from './payment';
import santaRouter from './santa';

const router = Router();

// Fixes the mapping so /api/audio/stream is correctly routed to your file handler
router.use(healthRouter);
router.use('/health', healthRouter);
router.use('/audio', voiceRouter);     // This creates: /api/audio/stream
router.use('/payment', paymentRouter); // This creates: /api/payment/checkout
router.use('/santa', santaRouter);     // This creates: /api/santa/process-session

export default router;
